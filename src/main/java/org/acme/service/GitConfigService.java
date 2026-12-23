package org.acme.service;

import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.acme.config.SecretResolutionService;
import org.acme.dto.ConfigResponse;
import org.acme.dto.ConfigSnapshot;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Сервис синхронизации конфигураций из Git-репозитория и сборки итогового набора свойств для приложения и профиля.
 */
@ApplicationScoped
public class GitConfigService {

    private static final Logger log = LoggerFactory.getLogger(GitConfigService.class);

    private final Path localDir;
    private final String repoUrl;
    private final String branch;
    private final SecretResolutionService secretResolutionService;

    private final AtomicReference<ConfigSnapshot> snapshotRef =
            new AtomicReference<>(ConfigSnapshot.empty());

    /**
     * Инициализирует сервис параметрами Git-репозитория и сервисом разрешения секретов.
     */
    @Inject
    public GitConfigService(
            @ConfigProperty(name = "sys-config-server.git.local-dir") String localDir,
            @ConfigProperty(name = "sys-config-server.git.repo-url") String repoUrl,
            @ConfigProperty(name = "sys-config-server.git.branch", defaultValue = "main") String branch,
            SecretResolutionService secretResolutionService) {
        this.localDir = Path.of(localDir);
        this.repoUrl = repoUrl;
        this.branch = branch;
        this.secretResolutionService = secretResolutionService;
        log.info("Initialized Git config service repoUrl={} branch={} localDir={}",
                this.repoUrl, this.branch, this.localDir);
    }

    /**
     * Запускает первичную синхронизацию конфигураций при старте приложения.
     */
    void onStart(@Observes StartupEvent event) {
        log.info("Triggering initial Git configuration sync on startup");
        sync();
    }

    /**
     * Выполняет синхронизацию локального клона Git-репозитория с удалённой веткой, обновляет снимок и сбрасывает кэш секретов.
     */
    @Scheduled(every = "{sys-config-server.git.sync-interval:30s}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    public synchronized void sync() {
        log.info("Starting Git repository sync repoUrl={} branch={}", repoUrl, branch);
        try {
            ensureRepository();
            runGit("fetch", "--depth=1", "origin", branch);
            runGit("reset", "--hard", "origin/" + branch);
            String commitHash = runGit("rev-parse", "--short", "HEAD").trim();

            String previousCommit = snapshotRef.get().commit();
            snapshotRef.set(new ConfigSnapshot(commitHash, localDir));
            secretResolutionService.clearCaches();
            log.info("Completed Git repository sync branch={} previousCommit={} commit={}",
                    branch, previousCommit, commitHash);
        } catch (Exception e) {
            log.error("Git configuration sync failed repoUrl={} branch={}", repoUrl, branch, e);
            throw new IllegalStateException("Git config sync failed", e);
        }
    }

    /**
     * Собирает итоговый словарь свойств для приложения и профиля с учётом приоритета файлов и разворачивания секретов.
     */
    public ConfigResponse resolve(String application, String profile) {
        ConfigSnapshot snap = snapshotRef.get();
        Map<String, String> merged = new LinkedHashMap<>();
        int loadedFiles = 0;

        for (Path file : candidates(snap.root(), application, profile)) {
            if (!Files.isRegularFile(file)) {
                log.debug("Configuration candidate file not found path={}", file);
                continue;
            }
            if (isYaml(file)) {
                loadYaml(file, merged);
            } else {
                loadProperties(file, merged);
            }
            loadedFiles++;
            log.debug("Loaded configuration file path={} accumulatedProperties={}", file, merged.size());
        }

        String effectiveProfile = hasProfile(profile) ? profile : "default";
        if (loadedFiles == 0) {
            log.warn("No configuration files found application={} profile={} commit={}",
                    application, effectiveProfile, snap.commit());
        }

        secretResolutionService.resolveAll(merged);
        log.debug("Resolved configuration application={} profile={} commit={} filesLoaded={} properties={}",
                application, effectiveProfile, snap.commit(), loadedFiles, merged.size());

        return new ConfigResponse(application, profile, snap.commit(), merged);
    }

    /**
     * Возвращает короткий хэш текущего синхронизированного коммита или значение none до первой синхронизации.
     */
    public String currentVersion() {
        return snapshotRef.get().commit();
    }

    /**
     * Формирует список путей к файлам конфигурации в порядке возрастания приоритета наложения свойств.
     */
    private List<Path> candidates(Path root, String application, String profile) {
        List<String> logicalNames = new ArrayList<>();
        logicalNames.add("application");
        if (hasProfile(profile)) {
            logicalNames.add("application-" + profile);
        }
        if (application != null && !application.isBlank()) {
            logicalNames.add(application + "/application");
            logicalNames.add(application + "/" + application);
            if (hasProfile(profile)) {
                logicalNames.add(application + "/application-" + profile);
                logicalNames.add(application + "/" + application + "-" + profile);
            }
        }

        List<Path> result = new ArrayList<>();
        for (String name : logicalNames) {
            for (String extension : List.of(".yaml", ".yml", ".properties")) {
                result.add(root.resolve(name + extension));
            }
        }
        return result;
    }

    /**
     * Проверяет, задан ли непустой и валидный профиль конфигурации.
     */
    private boolean hasProfile(String profile) {
        return profile != null && !profile.isBlank() && !"null".equalsIgnoreCase(profile);
    }

    /**
     * Определяет, имеет ли файл расширение YAML.
     */
    private boolean isYaml(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".yaml") || name.endsWith(".yml");
    }

    /**
     * Клонирует Git-репозиторий при первом запуске, если локальный клон ещё отсутствует.
     */
    private void ensureRepository() throws IOException, InterruptedException {
        if (!Files.isDirectory(localDir.resolve(".git"))) {
            if (localDir.getParent() != null) {
                Files.createDirectories(localDir.getParent());
            }
            log.info("Cloning Git configuration repository repoUrl={} branch={} localDir={}",
                    repoUrl, branch, localDir);
            runGit("clone", "--branch", branch, "--single-branch", "--depth=1", repoUrl, localDir.toString());
        }
    }

    /**
     * Загружает файл формата properties в кодировке UTF-8 и добавляет его свойства в целевую карту.
     */
    private void loadProperties(Path file, Map<String, String> target) {
        Properties props = new Properties();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            props.load(reader);
            for (String name : props.stringPropertyNames()) {
                target.put(name, props.getProperty(name));
            }
        } catch (IOException e) {
            log.error("Failed to read properties file path={}", file, e);
            throw new IllegalStateException("Failed to read properties file: " + file, e);
        }
    }

    /**
     * Загружает YAML-файл и преобразует его вложенную структуру в плоские ключи в целевой карте.
     */
    private void loadYaml(Path file, Map<String, String> target) {
        Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        try (InputStream in = Files.newInputStream(file)) {
            Object root = yaml.load(in);
            flatten("", root, target);
        } catch (IOException e) {
            log.error("Failed to read YAML file path={}", file, e);
            throw new IllegalStateException("Failed to read yaml file: " + file, e);
        }
    }

    /**
     * Рекурсивно преобразует вложенные словари и списки YAML в плоские пары ключ-значение.
     */
    private void flatten(String prefix, Object value, Map<String, String> target) {
        if (value == null) {
            return;
        }
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = prefix.isEmpty()
                        ? String.valueOf(entry.getKey())
                        : prefix + "." + entry.getKey();
                flatten(key, entry.getValue(), target);
            }
            return;
        }
        if (value instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                flatten(prefix + "[" + i + "]", list.get(i), target);
            }
            return;
        }
        target.put(prefix, String.valueOf(value));
    }

    /**
     * Запускает системную команду git с заданными аргументами и возвращает её объединённый вывод.
     */
    private String runGit(String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));

        String subcommand = args.length > 0 ? args[0] : "";
        log.debug("Executing git command subcommand={} localDir={}", subcommand, localDir);

        ProcessBuilder pb = new ProcessBuilder(command);
        if (Files.isDirectory(localDir.resolve(".git"))) {
            pb.directory(localDir.toFile());
        }
        pb.redirectErrorStream(true);

        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            log.error("Git command failed subcommand={} exitCode={} output={}", subcommand, exitCode, output.trim());
            throw new IOException("git command failed (" + exitCode + "): " + output);
        }
        return output;
    }
}
