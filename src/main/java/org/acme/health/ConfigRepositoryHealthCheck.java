package org.acme.health;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.acme.service.GitConfigService;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Проверка готовности сервиса, подтверждающая наличие успешной синхронизации Git-репозитория конфигураций.
 */
@Readiness
@ApplicationScoped
public class ConfigRepositoryHealthCheck implements HealthCheck {

    private static final Logger log = LoggerFactory.getLogger(ConfigRepositoryHealthCheck.class);
    private static final String NOT_SYNCED = "none";

    @Inject
    GitConfigService configService;

    /**
     * Выполняет проверку готовности и возвращает статус синхронизации с текущей версией коммита.
     */
    @Override
    public HealthCheckResponse call() {
        String version = configService.currentVersion();
        String safeVersion = version == null ? NOT_SYNCED : version;
        boolean synced = version != null && !NOT_SYNCED.equals(version);

        if (!synced) {
            log.warn("Readiness check failed because Git repository is not synced version={}", safeVersion);
        } else {
            log.debug("Readiness check succeeded version={}", safeVersion);
        }

        return HealthCheckResponse.named("config-repository")
                .status(synced)
                .withData("version", safeVersion)
                .build();
    }
}
