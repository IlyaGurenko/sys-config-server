package org.acme.dto;

import java.nio.file.Path;

/**
 * Неизменяемый снимок синхронизированного Git-репозитория с хэшем коммита и корневым каталогом.
 */
public record ConfigSnapshot(String commit, Path root) {

    /**
     * Создаёт пустой снимок конфигурации для начального состояния до первой синхронизации.
     */
    public static ConfigSnapshot empty() {
        return new ConfigSnapshot("none", Path.of(System.getProperty("java.io.tmpdir"), "empty-config"));
    }
}
