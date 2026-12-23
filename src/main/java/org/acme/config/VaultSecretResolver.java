package org.acme.config;

import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

/**
 * Резолвер секретов из HashiCorp Vault KV, извлекающий значения по ссылкам формата vault:path#field с кэшированием.
 */
@ApplicationScoped
public class VaultSecretResolver implements SecretResolver {

    private static final Logger log = LoggerFactory.getLogger(VaultSecretResolver.class);
    private static final String PREFIX = "vault:";

    private final String address;
    private final String token;
    private final String namespace;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    /**
     * Инициализирует клиент Vault KV с адресом сервера, токеном доступа и опциональным пространством имён.
     */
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

        if (!this.token.isBlank()) {
            log.info("Initialized Vault KV secret resolver address={} namespaceConfigured={}",
                    this.address, !this.namespace.isBlank());
        } else {
            log.warn("Vault KV secret resolver initialized without token address={}", this.address);
        }
    }

    /**
     * Возвращает имя стратегии резолвера Vault.
     */
    @Override
    public String name() {
        return "vault";
    }

    /**
     * Проверяет, начинается ли значение с префикса vault:.
     */
    @Override
    public boolean supports(String value) {
        return value != null && value.startsWith(PREFIX);
    }

    /**
     * Возвращает значение секрета из кэша или запрашивает его из Vault KV.
     */
    @Override
    public String resolve(String value) {
        return cache.computeIfAbsent(value, this::fetchSecret);
    }

    /**
     * Очищает локальный кэш загруженных секретов Vault KV.
     */
    @Override
    public void clearCache() {
        int size = cache.size();
        cache.clear();
        log.debug("Cleared Vault KV secret cache entries={}", size);
    }

    /**
     * Выполняет HTTP-запрос к Vault KV API и извлекает указанное поле секрета.
     */
    private String fetchSecret(String ref) {
        if (token.isBlank()) {
            log.error("Vault KV request rejected because token is not configured");
            throw new IllegalStateException("Vault token is not configured (config-server.secrets.vault.token)");
        }

        String withoutPrefix = ref.substring(PREFIX.length());
        int hashIndex = withoutPrefix.indexOf('#');
        if (hashIndex <= 0 || hashIndex == withoutPrefix.length() - 1) {
            log.error("Invalid Vault KV reference format ref={}", ref);
            throw new IllegalArgumentException("Invalid Vault reference format: " + ref);
        }

        String path = withoutPrefix.substring(0, hashIndex);
        String field = withoutPrefix.substring(hashIndex + 1);
        String normalizedPath = path.startsWith("/") ? path.substring(1) : path;
        URI uri = URI.create(address + "/v1/" + normalizedPath);

        log.debug("Fetching secret from Vault KV path={} field={}", normalizedPath, field);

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
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Vault KV secret request interrupted path={} field={}", normalizedPath, field, e);
            throw new IllegalStateException("Failed to resolve Vault secret: " + ref, e);
        } catch (Exception e) {
            log.error("Failed to resolve Vault KV secret path={} field={}", normalizedPath, field, e);
            throw new IllegalStateException("Failed to resolve Vault secret: " + ref, e);
        }
    }
}
