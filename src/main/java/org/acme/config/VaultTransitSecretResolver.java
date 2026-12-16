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
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Шифрование и расшифровка значений конфигов через Vault Transit.
 *
 * В отличие от KV ({@link VaultSecretResolver}), где секрет целиком хранится в Vault,
 * здесь в Git можно коммитить шифртекст: {@code vault-transit:vault:v1:...}.
 * Ключ шифрования остаётся в Vault, конфиг-сервер только вызывает
 * {@code /v1/transit/{encrypt|decrypt}/<key>}.
 */
@ApplicationScoped
public class VaultTransitSecretResolver implements SecretResolver {

    private static final String PREFIX = "vault-transit:";

    private final String address;
    private final String token;
    private final String namespace;
    private final String keyName;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    public VaultTransitSecretResolver(
            @ConfigProperty(name = "sys-config-server.secrets.vault.address", defaultValue = "http://127.0.0.1:8200") String address,
            @ConfigProperty(name = "sys-config-server.secrets.vault.token") Optional<String> token,
            @ConfigProperty(name = "sys-config-server.secrets.vault.namespace") Optional<String> namespace,
            @ConfigProperty(name = "sys-config-server.secrets.vault.transit-key", defaultValue = "itone-config") String keyName,
            ObjectMapper objectMapper) {
        this.address = address != null && address.endsWith("/")
                ? address.substring(0, address.length() - 1)
                : address;
        this.token = token.orElse("");
        this.namespace = namespace.orElse("");
        this.keyName = keyName;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .build();
    }

    @Override
    public String name() {
        // То же имя, что у KV-резолвера: режим mode=vault включает оба механизма Vault.
        return "vault";
    }

    @Override
    public boolean supports(String value) {
        return value != null && value.startsWith(PREFIX) && value.length() > PREFIX.length();
    }

    @Override
    public String resolve(String value) {
        return cache.computeIfAbsent(value, this::decrypt);
    }

    @Override
    public void clearCache() {
        cache.clear();
    }

    /**
     * Шифрует значение и возвращает готовую ссылку для Git:
     * {@code vault-transit:vault:v1:...}.
     */
    public String encrypt(String plainText) {
        String plainBase64 = Base64.getEncoder().encodeToString(plainText.getBytes(StandardCharsets.UTF_8));
        String cipherText = call("encrypt", Map.of("plaintext", plainBase64), "ciphertext");
        return PREFIX + cipherText;
    }

    private String decrypt(String reference) {
        String cipherText = reference.substring(PREFIX.length());
        String plainBase64 = call("decrypt", Map.of("ciphertext", cipherText), "plaintext");
        return new String(Base64.getDecoder().decode(plainBase64), StandardCharsets.UTF_8);
    }

    private String call(String operation, Map<String, String> body, String responseField) {
        if (token.isBlank()) {
            throw new IllegalStateException("Vault token is not configured (config-server.secrets.vault.token)");
        }

        URI uri = URI.create(address + "/v1/transit/" + operation + "/" + keyName);
        HttpResponse<String> response;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(5))
                    .header("X-Vault-Token", token)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(body), StandardCharsets.UTF_8));
            if (!namespace.isBlank()) {
                builder.header("X-Vault-Namespace", namespace);
            }
            response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Vault transit " + operation + " was interrupted", e);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to call Vault transit " + operation, e);
        }

        if (response.statusCode() != 200) {
            throw new IllegalStateException("Vault transit " + operation + " returned HTTP "
                    + response.statusCode() + ": " + truncate(response.body()));
        }

        try {
            JsonNode root = objectMapper.readTree(response.body());
            JsonNode fieldNode = root.path("data").path(responseField);
            if (fieldNode.isMissingNode() || fieldNode.isNull()) {
                throw new IllegalStateException("Field '" + responseField + "' not found in Vault transit response");
            }
            return fieldNode.asString();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to parse Vault transit " + operation + " response", e);
        }
    }

    private String truncate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= 200 ? value : value.substring(0, 200) + "...";
    }
}
