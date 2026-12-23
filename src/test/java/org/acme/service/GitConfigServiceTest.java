package org.acme.service;

import org.acme.config.SecretResolutionService;
import org.acme.dto.ConfigResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

@DisplayName("Тесты сервиса конфигураций из Git")
class GitConfigServiceTest {

    @TempDir
    Path temp;

    @Test
    @DisplayName("Объединяет YAML, properties и профильные файлы с корректным приоритетом")
    void mergesYamlPropertiesAndProfileWithCorrectPriority() throws Exception {
        Path origin = temp.resolve("origin");
        Path serviceDir = origin.resolve("demo-service");
        Files.createDirectories(serviceDir);

        write(origin.resolve("application.yaml"), "common:\n  value: root\nrootOnly: \"y\"\n");
        write(serviceDir.resolve("application.yaml"), "common:\n  value: service\nplain: 42\n");
        write(serviceDir.resolve("application.properties"), "common.value=service-props\npropertiesOnly=true\n");
        write(serviceDir.resolve("application-docker.yaml"),
                "common:\n  value: docker\n"
                        + "nested:\n  list:\n    - a\n    - b\n"
                        + "secret:\n  value: \"vault-not-resolved\"\n"
                        + "cyrillic: \"привет\"\n");

        git(origin, "init", "-b", "main");
        git(origin, "add", ".");
        git(origin, "commit", "-m", "init");

        SecretResolutionService secrets = new SecretResolutionService("none", false, List.of());
        GitConfigService service = new GitConfigService(
                temp.resolve("clone").toString(),
                origin.toUri().toString(),
                "main",
                secrets);

        service.sync();
        ConfigResponse response = service.resolve("demo-service", "docker");
        Map<String, String> properties = response.properties();

        assertEquals("demo-service", response.application());
        assertEquals("docker", response.profile());
        assertNotEquals("none", response.version());

        // Профильный YAML перекрывает базовый YAML и properties того же логического имени.
        assertEquals("docker", properties.get("common.value"));
        // values из разных файлов сохраняются
        assertEquals("42", properties.get("plain"));
        assertEquals("true", properties.get("propertiesOnly"));
        assertEquals("y", properties.get("rootOnly"));
        // списки разворачиваются в Spring-нотацию
        assertEquals("a", properties.get("nested.list[0]"));
        assertEquals("b", properties.get("nested.list[1]"));
        // режим none не трогает секреты
        assertEquals("vault-not-resolved", properties.get("secret.value"));
        // UTF-8 не ломается
        assertEquals("привет", properties.get("cyrillic"));
    }

    @Test
    @DisplayName("Не загружает профильные файлы при запросе конфигурации без профиля")
    void requestWithoutProfileDoesNotReadProfileFiles() throws Exception {
        Path origin = temp.resolve("origin2");
        Path serviceDir = origin.resolve("demo-service");
        Files.createDirectories(serviceDir);

        write(serviceDir.resolve("application.yaml"), "value: base\n");
        write(serviceDir.resolve("application-docker.yaml"), "value: docker\n");

        git(origin, "init", "-b", "main");
        git(origin, "add", ".");
        git(origin, "commit", "-m", "init");

        GitConfigService service = new GitConfigService(
                temp.resolve("clone2").toString(),
                origin.toUri().toString(),
                "main",
                new SecretResolutionService("none", false, List.of()));
        service.sync();

        assertEquals("base", service.resolve("demo-service", null).properties().get("value"));
    }

    private void write(Path path, String content) throws IOException {
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }

    private void git(Path dir, String... args) throws IOException, InterruptedException {
        java.util.List<String> command = new java.util.ArrayList<>();
        command.add("git");
        command.add("-c");
        command.add("user.name=test");
        command.add("-c");
        command.add("user.email=test@example.com");
        command.addAll(List.of(args));

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(dir.toFile());
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = process.waitFor();
        if (exit != 0) {
            throw new IllegalStateException("git " + String.join(" ", args) + " failed: " + output);
        }
    }
}
