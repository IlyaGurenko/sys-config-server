package org.acme.config;

import io.quarkus.arc.All;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Сервис разрешения секретов в итоговом наборе свойств конфигурации с поддержкой строгого и мягкого режимов обработки ошибок.
 */
@ApplicationScoped
public class SecretResolutionService {

    private static final Logger log = LoggerFactory.getLogger(SecretResolutionService.class);

    private final String mode;
    private final boolean strict;
    private final List<SecretResolver> resolvers;

    /**
     * Инициализирует сервис разрешения секретов с заданным режимом работы, флагом строгости и списком доступных резолверов.
     */
    public SecretResolutionService(
            @ConfigProperty(name = "sys-config-server.secrets.mode", defaultValue = "all") String mode,
            @ConfigProperty(name = "sys-config-server.secrets.strict", defaultValue = "false") boolean strict,
            @All List<SecretResolver> resolvers) {
        this.mode = mode.trim().toLowerCase(Locale.ROOT);
        this.strict = strict;
        this.resolvers = resolvers;
        log.info("Initialized secret resolution service mode={} strict={} resolvers={}",
                this.mode, this.strict, this.resolvers.size());
    }

    /**
     * Разворачивает все поддерживаемые секретные значения в переданной карте свойств на месте.
     */
    public void resolveAll(Map<String, String> properties) {
        if ("none".equals(mode)) {
            log.debug("Skipping secret resolution because mode=none properties={}", properties.size());
            return;
        }
        log.debug("Resolving secrets across configuration properties count={}", properties.size());
        properties.replaceAll((key, value) -> resolveSafely(key, value));
    }

    /**
     * Разворачивает отдельное значение конфигурации с помощью первого подходящего и разрешённого резолвера.
     */
    public String resolveValue(String value) {
        if (value == null || "none".equals(mode)) {
            return value;
        }
        for (SecretResolver resolver : resolvers) {
            if (isAllowed(resolver) && resolver.supports(value)) {
                log.debug("Resolving secret placeholder resolver={}", resolver.name());
                return resolver.resolve(value);
            }
        }
        return value;
    }

    /**
     * Сбрасывает внутренние кэши всех зарегистрированных резолверов секретов.
     */
    public void clearCaches() {
        log.debug("Clearing caches for secret resolvers count={}", resolvers.size());
        resolvers.forEach(SecretResolver::clearCache);
    }

    /**
     * Разрешает секрет для отдельного свойства с учётом режима strict, оставляя исходное значение при ошибке в нестрогом режиме.
     */
    private String resolveSafely(String key, String value) {
        try {
            return resolveValue(value);
        } catch (RuntimeException e) {
            if (strict) {
                log.error("Failed to resolve secret in strict mode property={}", key, e);
                throw new IllegalStateException("Failed to resolve secret for property '" + key + "'", e);
            }
            log.warn("Failed to resolve secret, keeping raw value property={} reason={}", key, e.getMessage());
            return value;
        }
    }

    /**
     * Проверяет, разрешено ли использование указанного резолвера в текущем режиме работы сервиса.
     */
    private boolean isAllowed(SecretResolver resolver) {
        return "all".equals(mode) || resolver.name().equalsIgnoreCase(mode);
    }
}
