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
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Сервис синхронизации настроек из Git-репозитория и сборки итогового конфига
 * для пары (application, profile).
 *
 * Идея архитектуры:
 * 1. Держим локальный клон репозитория на диске и периодически обновляем его через git fetch + git reset --hard.
 * 2. Храним в памяти неизменяемый (по сути) снимок состояния ConfigSnapshot через AtomicReference:
 *    читающие потоки REST API не блокируются во время синхронизации и всегда видят согласованную пару (commit, root).
 * 3. После мёржа файлов конфигурации секреты (vault:..., ENC(...)) разворачиваются SecretResolutionService.
 */
@ApplicationScoped
public class GitConfigService {

    private final Path localDir;
    private final String repoUrl;
    private final String branch;
    private final SecretResolutionService secretResolutionService;

    // Атомарная ссылка на актуальный снимок репозитория: безопасное чтение без блокировок на каждом GET-запросе.
    private final AtomicReference<ConfigSnapshot> snapshotRef =
            new AtomicReference<>(ConfigSnapshot.empty());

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
    }

    /**
     * Вызывается один раз при старте приложения.
     * Первичная синхронизация при старте гарантирует, что к моменту приёма трафика конфиги уже загружены.
     */
    void onStart(@Observes StartupEvent event) {
        sync();
    }

    /**
     * Периодическая синхронизация с Git.
     * concurrentExecution = SKIP защищает от наложения задач, если предыдущий git fetch/reset ещё выполняется.
     * synchronized гарантирует, что два потока (например, планировщик и ручной /refresh) не дернут git параллельно.
     */
    @Scheduled(every = "{sys-config-server.git.sync-interval:30s}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    public synchronized void sync() {
        try {
            ensureRepository();
            // --depth=1 тянет только последний коммит ветки — быстрее и экономит место на диске.
            runGit("fetch", "--depth=1", "origin", branch);
            // Приводим рабочую копию строго к состоянию удалённой ветки, чтобы избежать локальных расхождений.
            runGit("reset", "--hard", "origin/" + branch);
            String commitHash = runGit("rev-parse", "--short", "HEAD").trim();

            // Публикуем новый снимок атомарно после успешного обновления репозитория.
            snapshotRef.set(new ConfigSnapshot(commitHash, localDir));
            // Сбрасываем кэш секретов, чтобы изменения в Vault подхватывались вместе с новым коммитом.
            secretResolutionService.clearCaches();
        } catch (Exception e) {
            throw new IllegalStateException("Git config sync failed", e);
        }
    }

    /**
     * Собирает итоговый словарь свойств для сервиса (application) и профиля (profile).
     * Порядок файлов задаёт приоритет: последующие файлы перезаписывают ключи из предыдущих.
     * Поддерживаются .properties, .yaml и .yml; для одинакового логического имени .properties приоритетнее.
     */
    public ConfigResponse resolve(String application, String profile) {
        ConfigSnapshot snap = snapshotRef.get();
        // LinkedHashMap сохраняет порядок ключей и удобно читается при сериализации в JSON.
        Map<String, String> merged = new LinkedHashMap<>();

        for (Path file : candidates(snap.root(), application, profile)) {
            if (!Files.isRegularFile(file)) {
                continue;
            }
            if (isYaml(file)) {
                loadYaml(file, merged);
            } else {
                loadProperties(file, merged);
            }
        }

        // Секреты разворачиваются после мёржа: побеждает значение из файла с более высоким приоритетом.
        secretResolutionService.resolveAll(merged);

        return new ConfigResponse(application, profile, snap.commit(), merged);
    }

    /**
     * Текущая версия конфига (короткий hash коммита) или "none", если репозиторий ещё не синхронизирован.
     */
    public String currentVersion() {
        return snapshotRef.get().commit();
    }

    /**
     * Список файлов в порядке возрастания приоритета.
     * Для одного логического имени сначала читается YAML, затем properties — properties перекрывает YAML.
     */
    private List<Path> candidates(Path root, String application, String profile) {
        List<String> logicalNames = new ArrayList<>();
        logicalNames.add("application");
        if (hasProfile(profile)) {
            logicalNames.add("application-" + profile);
        }
        if (application != null && !application.isBlank()) {
            logicalNames.add(application + "/application");
            // Обратная совместимость: {app}/{app}.yaml используется исторически.
            logicalNames.add(application + "/" + application);
            // Профильные файлы — в конце, чтобы перекрывать базовые и legacy-файлы.
            if (hasProfile(profile)) {
                logicalNames.add(application + "/application-" + profile);
                logicalNames.add(application + "/" + application + "-" + profile);
            }
        }

        List<Path> result = new ArrayList<>();
        for (String name : logicalNames) {
            // Порядок расширений важен: .properties грузится последним и перекрывает YAML.
            for (String extension : List.of(".yaml", ".yml", ".properties")) {
                result.add(root.resolve(name + extension));
            }
        }
        return result;
    }

    private boolean hasProfile(String profile) {
        return profile != null && !profile.isBlank() && !"null".equalsIgnoreCase(profile);
    }

    private boolean isYaml(Path file) {
        String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        return name.endsWith(".yaml") || name.endsWith(".yml");
    }

    /**
     * Клонирует репозиторий при первом запуске, если в localDir ещё нет каталога .git.
     */
    private void ensureRepository() throws IOException, InterruptedException {
        if (!Files.isDirectory(localDir.resolve(".git"))) {
            if (localDir.getParent() != null) {
                Files.createDirectories(localDir.getParent());
            }
            runGit("clone", "--branch", branch, "--single-branch", "--depth=1", repoUrl, localDir.toString());
        }
    }

    /**
     * Загружает один .properties файл и накладывает его пары ключ-значение поверх целевой карты.
     * Читаем через Reader в UTF-8, чтобы не зависеть от ISO-8859-1 семантики Properties.load(InputStream).
     */
    private void loadProperties(Path file, Map<String, String> target) {
        Properties props = new Properties();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            props.load(reader);
            for (String name : props.stringPropertyNames()) {
                target.put(name, props.getProperty(name));
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read properties file: " + file, e);
        }
    }

    /**
     * Загружает YAML-файл и разворачивает вложенную структуру в плоские ключи через точку.
     * Списки разворачиваются в Spring-нотацию key[0], key[1].
     */
    private void loadYaml(Path file, Map<String, String> target) {
        Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        try (InputStream in = Files.newInputStream(file)) {
            Object root = yaml.load(in);
            flatten("", root, target);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read yaml file: " + file, e);
        }
    }

    @SuppressWarnings("unchecked")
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
     * Запускает системную утилиту git через ProcessBuilder.
     * Для Native Image такой подход часто проще JGit: не тянет лишнюю рефлексию и опирается на бинарник git в окружении.
     */
    private String runGit(String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add("git");
        command.addAll(List.of(args));

        ProcessBuilder pb = new ProcessBuilder(command);
        // Если репозиторий уже склонирован, выполняем git-команды внутри его директории.
        if (Files.isDirectory(localDir.resolve(".git"))) {
            pb.directory(localDir.toFile());
        }
        // Объединяем stdout и stderr, чтобы при ошибке увидеть полный текст сообщения от git.
        pb.redirectErrorStream(true);

        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new IOException("git command failed (" + exitCode + "): " + output);
        }
        return output;
    }
}
