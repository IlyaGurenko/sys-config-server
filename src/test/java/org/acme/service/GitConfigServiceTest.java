package org.acme.service;

import org.acme.dto.ConfigResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GitConfigServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void resolvesAndFlattensYamlWithProfilePrecedence() throws Exception {
        Files.writeString(tempDir.resolve("application.yaml"), """
                app:
                  greeting: Hello from common
                  env: default
                """);

        Path appDir = tempDir.resolve("app-changer");
        Files.createDirectories(appDir);
        Files.writeString(appDir.resolve("app-changer.yml"), """
                app:
                  env: prod
                kafka:
                  brokers:
                    - kafka-1:9092
                    - kafka-2:9092
                """);
        Files.writeString(appDir.resolve("app-changer-dev.yaml"), """
                app:
                  env: dev
                db:
                  port: 5432
                """);

        GitConfigService service = new GitConfigService(
                tempDir.toString(),
                "file:///unused",
                "main"
        );

        ConfigResponse response = service.resolveFromRoot(tempDir, "abc1234", "app-changer", "dev");

        assertEquals("app-changer", response.application());
        assertEquals("dev", response.profile());
        assertEquals("abc1234", response.version());
        assertEquals("Hello from common", response.properties().get("app.greeting"));
        assertEquals("dev", response.properties().get("app.env"));
        assertEquals("kafka-1:9092", response.properties().get("kafka.brokers[0]"));
        assertEquals("kafka-2:9092", response.properties().get("kafka.brokers[1]"));
        assertEquals("5432", response.properties().get("db.port"));
    }
}
