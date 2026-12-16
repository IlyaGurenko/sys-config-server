package org.acme.config;


import io.quarkus.arc.All;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Разворачивает секреты в собранном наборе свойств.
 *
 * По умолчанию ошибка разворачивания отдельного секрета не роняет выдачу конфига:
 * значение остаётся сырым (vault:... / ENC(...)), а в лог пишется предупреждение.
 * Строгий режим включается через config-server.secrets.strict=true.
 */
@ApplicationScoped
public class SecretResolutionService {

    private final String mode;
    private final boolean strict;
    private final List<SecretResolver> resolvers;

    public SecretResolutionService(
            @ConfigProperty(name = "sys-config-server.secrets.mode", defaultValue = "all") String mode,
            @ConfigProperty(name = "sys-config-server.secrets.strict", defaultValue = "false") boolean strict,
            @All List<SecretResolver> resolvers) {
        this.mode = mode.trim().toLowerCase(Locale.ROOT);
        this.strict = strict;
        this.resolvers = resolvers;
    }

    public void resolveAll(Map<String, String> properties) {
        if ("none".equals(mode)) {
            return;
        }
        properties.replaceAll((key, value) -> resolveSafely(key, value));
    }

    public String resolveValue(String value) {
        if (value == null || "none".equals(mode)) {
            return value;
        }
        for (SecretResolver resolver : resolvers) {
            if (isAllowed(resolver) && resolver.supports(value)) {
                return resolver.resolve(value);
            }
        }
        return value;
    }

    public void clearCaches() {
        resolvers.forEach(SecretResolver::clearCache);
    }

    private String resolveSafely(String key, String value) {
        try {
            return resolveValue(value);
        } catch (RuntimeException e) {
            if (strict) {
                throw new IllegalStateException("Failed to resolve secret for property '" + key + "'", e);
            }
            System.err.println("Failed to resolve secret for property '" + key + "': " + e.getMessage());
            return value;
        }
    }

    private boolean isAllowed(SecretResolver resolver) {
        return "all".equals(mode) || resolver.name().equalsIgnoreCase(mode);
    }
}
