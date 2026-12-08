package org.acme.config;


import io.quarkus.arc.All;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.List;
import java.util.Locale;
import java.util.Map;

@ApplicationScoped
public class SecretResolutionService {

    private final String mode;
    private final List<SecretResolver> resolvers;

    public SecretResolutionService(
            @ConfigProperty(name = "config-server.secrets.mode", defaultValue = "all") String mode,
            @All List<SecretResolver> resolvers) {
        this.mode = mode.trim().toLowerCase(Locale.ROOT);
        this.resolvers = resolvers;
    }

    public void resolveAll(Map<String, String> properties) {
        if ("none".equals(mode)) {
            return;
        }
        properties.replaceAll((key, value) -> resolveValue(value));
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

    private boolean isAllowed(SecretResolver resolver) {
        return "all".equals(mode) || resolver.name().equalsIgnoreCase(mode);
    }
}