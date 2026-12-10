package org.acme.health;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.acme.service.GitConfigService;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;

/**
 * Readiness-проверка: конфиг-сервер готов принимать трафик только когда
 * Git-репозиторий успешно синхронизирован (известен hash коммита).
 */
@Readiness
@ApplicationScoped
public class ConfigRepositoryHealthCheck implements HealthCheck {

    private static final String NOT_SYNCED = "none";

    @Inject
    GitConfigService configService;

    @Override
    public HealthCheckResponse call() {
        String version = configService.currentVersion();
        boolean synced = version != null && !NOT_SYNCED.equals(version);

        return HealthCheckResponse.named("config-repository")
                .status(synced)
                .withData("version", version == null ? NOT_SYNCED : version)
                .build();
    }
}
