package org.acme.dto;



import java.nio.file.Path;

public record ConfigSnapshot(String commit, Path root) {
    public static ConfigSnapshot empty() {
        return new ConfigSnapshot("none", Path.of(System.getProperty("java.io.tmpdir"), "empty-config"));
    }
}