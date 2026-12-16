package org.acme.config;

import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@ApplicationScoped
public class VaultSecretResolver implements SecretResolver {

    private static final String PREFIX = "vault:";

    private final String address;
    private final String token;
    private final String namespace;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    public VaultSecretResolver(
            @ConfigProperty(name = "sys-config-server.secrets.vault.address", defaultValue = "http://127.0.0.1:8200") String address,
            @ConfigProperty(name = "sys-config-server.secrets.vault.token") Optional<String> token,
            @ConfigProperty(name = "sys-config-server.secrets.vault.namespace") Optional<String> namespace,
            ObjectMapper objectMapper) {
        this.address = address != null && address.endsWith("/")
                ? address.substring(0, address.length() - 1)
                : address;
        this.token = token.orElse("");
        this.namespace = namespace.orElse("");
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    @Override
    public String name() {
        return "vault";
    }

    @Override
    public boolean supports(String value) {
        return value != null && value.startsWith(PREFIX);
    }

    @Override
    public String resolve(String value) {
        return cache.computeIfAbsent(value, this::fetchSecret);
    }

    @Override
    public void clearCache() {
        cache.clear();
    }

    private String fetchSecret(String ref) {
        if (token.isBlank()) {
            throw new IllegalStateException("Vault token is not configured (config-server.secrets.vault.token)");
        }

        String withoutPrefix = ref.substring(PREFIX.length());
        int hashIndex = withoutPrefix.indexOf('#');
        if (hashIndex <= 0 || hashIndex == withoutPrefix.length() - 1) {
            throw new IllegalArgumentException("Invalid Vault reference format: " + ref);
        }

        String path = withoutPrefix.substring(0, hashIndex);
        String field = withoutPrefix.substring(hashIndex + 1);
        String normalizedPath = path.startsWith("/") ? path.substring(1) : path;
        URI uri = URI.create(address + "/v1/" + normalizedPath);

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(5))
                .header("X-Vault-Token", token)
                .GET();

        if (!namespace.isBlank()) {
            reqBuilder.header("X-Vault-Namespace", namespace);
        }

        try {
            HttpResponse<String> response = httpClient.send(
                    reqBuilder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            if (response.statusCode() != 200) {
                throw new IllegalStateException(
                        "Vault returned HTTP " + response.statusCode() + " for path " + normalizedPath);
            }

            JsonNode root = objectMapper.readTree(response.body());
            JsonNode fieldNode = root.path("data").path("data").path(field);
            if (fieldNode.isMissingNode() || fieldNode.isNull()) {
                throw new IllegalStateException("Field '" + field + "' not found in Vault secret " + normalizedPath);
            }
            return fieldNode.asString();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to resolve Vault secret: " + ref, e);
        }
    }
}