package org.acme.controller;


import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.acme.config.JasyptSecretResolver;
import org.acme.config.VaultTransitSecretResolver;
import org.acme.dto.ConfigResponse;
import org.acme.service.GitConfigService;
import io.micrometer.core.instrument.MeterRegistry;

@Path("/api/v1/config")
@Produces(MediaType.APPLICATION_JSON)
public class ConfigResource {

    @Inject
    GitConfigService configService;

    @Inject
    JasyptSecretResolver jasyptResolver;

    @Inject
    VaultTransitSecretResolver vaultTransitResolver;

    @Inject
    MeterRegistry meterRegistry;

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

    @POST
    @Path("/refresh")
    public Response refresh() {
        configService.sync();
        return Response.noContent().build();
    }


    @GET
    @Path("/{application}")
    public Response getConfig(@PathParam("application") String application) {
        ConfigResponse payload = resolveAndCount(application, null);
        return Response.ok(payload)
                .header("ETag", "\"" + payload.version() + "\"")
                .build();
    }


    @POST
    @Path("/encrypt")
    @Consumes(MediaType.TEXT_PLAIN)
    @Produces(MediaType.TEXT_PLAIN)
    public String encrypt(String plainValue) {
        return jasyptResolver.encrypt(plainValue);
    }

    /**
     * Шифрование значения ключом Vault Transit. Возвращает готовую для Git ссылку
     * {@code vault-transit:vault:v1:...}, которую затем разворачивает VaultTransitSecretResolver.
     */
    @POST
    @Path("/encrypt/vault")
    @Consumes(MediaType.TEXT_PLAIN)
    @Produces(MediaType.TEXT_PLAIN)
    public String encryptWithVault(String plainValue) {
        return vaultTransitResolver.encrypt(plainValue);
    }

    private ConfigResponse resolveAndCount(String application, String profile) {
        meterRegistry.counter(
                "itone_config_requests_total",
                "application", application,
                "profile", (profile != null && !profile.isBlank()) ? profile : "default"
        ).increment();
        return configService.resolve(application, profile);
    }
}