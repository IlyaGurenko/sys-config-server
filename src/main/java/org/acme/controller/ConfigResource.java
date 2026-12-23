package org.acme.controller;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.acme.config.JasyptSecretResolver;
import org.acme.config.VaultTransitSecretResolver;
import org.acme.dto.ConfigResponse;
import org.acme.service.GitConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * REST-контроллер для выдачи конфигураций приложений, принудительной синхронизации с Git и шифрования секретов.
 */
@Path("/api/v1/config")
@Produces(MediaType.APPLICATION_JSON)
public class ConfigResource {

    private static final Logger log = LoggerFactory.getLogger(ConfigResource.class);

    @Inject
    GitConfigService configService;

    @Inject
    JasyptSecretResolver jasyptResolver;

    @Inject
    VaultTransitSecretResolver vaultTransitResolver;

    @Inject
    MeterRegistry meterRegistry;

    /**
     * Возвращает собранную конфигурацию для указанного приложения и профиля с заголовком ETag.
     */
    @GET
    @Path("/{application}/{profile}")
    public Response getConfig(
            @PathParam("application") String application,
            @PathParam("profile") String profile) {
        ConfigResponse payload = resolveAndCount(application, profile);
        return Response.ok(payload)
                .header("ETag", "\"" + payload.version() + "\"")
                .build();
    }

    /**
     * Запускает внеочередную синхронизацию локального клона Git-репозитория конфигураций.
     */
    @POST
    @Path("/refresh")
    public Response refresh() {
        log.info("Received manual configuration refresh request");
        configService.sync();
        return Response.noContent().build();
    }

    /**
     * Возвращает базовую конфигурацию для указанного приложения без профиля с заголовком ETag.
     */
    @GET
    @Path("/{application}")
    public Response getConfig(@PathParam("application") String application) {
        ConfigResponse payload = resolveAndCount(application, null);
        return Response.ok(payload)
                .header("ETag", "\"" + payload.version() + "\"")
                .build();
    }

    /**
     * Шифрует переданное текстовое значение с помощью Jasypt и возвращает строку формата ENC(...).
     */
    @POST
    @Path("/encrypt")
    @Consumes(MediaType.TEXT_PLAIN)
    @Produces(MediaType.TEXT_PLAIN)
    public String encrypt(String plainValue) {
        log.info("Processing Jasypt encryption request");
        return jasyptResolver.encrypt(plainValue);
    }

    /**
     * Шифрует переданное текстовое значение ключом Vault Transit и возвращает готовую ссылку формата vault-transit:....
     */
    @POST
    @Path("/encrypt/vault")
    @Consumes(MediaType.TEXT_PLAIN)
    @Produces(MediaType.TEXT_PLAIN)
    public String encryptWithVault(String plainValue) {
        log.info("Processing Vault Transit encryption request");
        return vaultTransitResolver.encrypt(plainValue);
    }

    /**
     * Регистрирует метрику запроса и получает итоговую конфигурацию для приложения и профиля.
     */
    private ConfigResponse resolveAndCount(String application, String profile) {
        String effectiveProfile = (profile != null && !profile.isBlank()) ? profile : "default";
        meterRegistry.counter(
                "itone_config_requests_total",
                "application", application,
                "profile", effectiveProfile
        ).increment();
        ConfigResponse response = configService.resolve(application, profile);
        log.info("Served configuration request application={} profile={} version={} properties={}",
                application, effectiveProfile, response.version(), response.properties().size());
        return response;
    }
}
