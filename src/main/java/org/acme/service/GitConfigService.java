package org.acme.service;

import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import org.acme.dto.ConfigResponse;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Сервис синхронизации настроек из Git-репозитория и сборки итогового конфига
 * для пары (application, profile).
 *
 * Идея архитектуры:
 * 1. Держим локальный клон репозитория на диске и периодически обновляем его через git fetch + git reset --hard.
 * 2. Храним в памяти неизменяемый (по сути) снимок состояния ConfigSnapshot через AtomicReference:
 *    читающие потоки REST API не блокируются во время синхронизации и всегда видят согласованную пару (commit, root).
 */
@ApplicationScoped
public class GitConfigService {

    private final Path localDir;
    private final String repoUrl;
    private final String branch;

    // Атомарная ссылка на актуальный снимок репозитория: безопасное чтение без блокировок на каждом GET-запросе.
    private final AtomicReference<ConfigSnapshot> snapshotRef =
            new AtomicReference<>(ConfigSnapshot.empty());

    public GitConfigService(
            @ConfigProperty(name = "config-server.git.local-dir") String localDir,
            @ConfigProperty(name = "config-server.git.repo-url") String repoUrl,
            @ConfigProperty(name = "config-server.git.branch", defaultValue = "main") String branch) {
        this.localDir = Path.of(localDir);
        this.repoUrl = repoUrl;
        this.branch = branch;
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
    @Scheduled(every = "{config-server.git.sync-interval:30s}", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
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
        } catch (Exception e) {
            throw new IllegalStateException("Git config sync failed", e);
        }
    }

    /**
     * Собирает итоговый словарь свойств для сервиса (application) и профиля (profile) из YAML-файлов (.yml / .yaml).
     * Порядок файлов задаёт приоритет: последующие файлы перезаписывают ключи из предыдущих.
     */
    public ConfigResponse resolve(String application, String profile) {
        ConfigSnapshot snap = snapshotRef.get();
        return resolveFromRoot(snap.root(), snap.commit(), application, profile);
    }

    ConfigResponse resolveFromRoot(Path root, String commit, String application, String profile) {
        // LinkedHashMap сохраняет порядок ключей и удобно читается при сериализации в JSON.
        Map<String, String> merged = new LinkedHashMap<>();
        boolean hasProfile = profile != null && !profile.isBlank();

        List<Path> basePaths = new ArrayList<>();
        basePaths.add(root.resolve("application"));
        if (hasProfile) {
            basePaths.add(root.resolve("application-" + profile));
        }
        if (application != null && !application.isBlank()) {
            Path appDir = root.resolve(application);
            basePaths.add(appDir.resolve("application"));
            basePaths.add(appDir.resolve(application));
            if (hasProfile) {
                basePaths.add(appDir.resolve("application-" + profile));
                basePaths.add(appDir.resolve(application + "-" + profile));
            }
        }

        for (Path basePath : basePaths) {
            for (String ext : List.of(".yml", ".yaml")) {
                Path file = Path.of(basePath.toString() + ext);
                if (Files.isRegularFile(file)) {
                    loadYaml(file, merged);
                }
            }
        }

        return new ConfigResponse(application, profile, commit, merged);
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
     * Загружает один YAML-файл (.yml / .yaml), преобразует вложенную структуру в плоские ключи
     * с разделителем '.' и накладывает поверх целевой карты.
     */
    private void loadYaml(Path file, Map<String, String> target) {
        Yaml yaml = new Yaml();
        try (InputStream in = Files.newInputStream(file)) {
            for (Object document : yaml.loadAll(in)) {
                if (document instanceof Map<?, ?> map) {
                    flattenMap("", map, target);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read YAML file: " + file, e);
        }
    }

    private void flattenMap(String prefix, Map<?, ?> source, Map<String, String> target) {
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            String key = prefix.isEmpty()
                    ? String.valueOf(entry.getKey())
                    : prefix + "." + entry.getKey();
            flattenValue(key, entry.getValue(), target);
        }
    }

    private void flattenList(String prefix, List<?> list, Map<String, String> target) {
        for (int i = 0; i < list.size(); i++) {
            flattenValue(prefix + "[" + i + "]", list.get(i), target);
        }
    }

    private void flattenValue(String key, Object value, Map<String, String> target) {
        if (value instanceof Map<?, ?> nestedMap) {
            flattenMap(key, nestedMap, target);
        } else if (value instanceof List<?> nestedList) {
            flattenList(key, nestedList, target);
        } else {
            target.put(key, value == null ? "" : String.valueOf(value));
        }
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

    /**
     * Неизменяемый снимок состояния локального репозитория на момент конкретного коммита.
     */
    public record ConfigSnapshot(String commit, Path root) {
        static ConfigSnapshot empty() {
            // System.getProperty("java.io.tmpdir") работает одинаково на Windows и в Linux-контейнерах.
            return new ConfigSnapshot("none", Path.of(System.getProperty("java.io.tmpdir"), "empty-config"));
        }
    }


}