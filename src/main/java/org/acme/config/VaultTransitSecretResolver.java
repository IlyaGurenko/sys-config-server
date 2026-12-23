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
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Резолвер секретов на основе Vault Transit для шифрования и расшифровки значений формата vault-transit:... без хранения секретов в KV.
 */
@ApplicationScoped
public class VaultTransitSecretResolver implements SecretResolver {

    private static final Logger log = LoggerFactory.getLogger(VaultTransitSecretResolver.class);
    private static final String PREFIX = "vault-transit:";

    private final String address;
    private final String token;
    private final String namespace;
    private final String keyName;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    /**
     * Инициализирует клиент Vault Transit с адресом, токеном, пространством имён и именем ключа шифрования.
     */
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

        if (!this.token.isBlank()) {
            log.info("Initialized Vault Transit secret resolver address={} key={} namespaceConfigured={}",
                    this.address, this.keyName, !this.namespace.isBlank());
        } else {
            log.warn("Vault Transit secret resolver initialized without token address={} key={}",
                    this.address, this.keyName);
        }
    }

    /**
     * Возвращает имя стратегии резолвера Vault, общее с KV-резолвером.
     */
    @Override
    public String name() {
        return "vault";
    }

    /**
     * Проверяет, начинается ли значение с префикса vault-transit: и содержит ли шифртекст.
     */
    @Override
    public boolean supports(String value) {
        return value != null && value.startsWith(PREFIX) && value.length() > PREFIX.length();
    }

    /**
     * Возвращает расшифрованное значение из кэша или расшифровывает его через Vault Transit.
     */
    @Override
    public String resolve(String value) {
        return cache.computeIfAbsent(value, this::decrypt);
    }

    /**
     * Очищает локальный кэш расшифрованных значений Vault Transit.
     */
    @Override
    public void clearCache() {
        int size = cache.size();
        cache.clear();
        log.debug("Cleared Vault Transit secret cache entries={}", size);
    }

    /**
     * Шифрует исходную строку через Vault Transit и возвращает ссылку формата vault-transit:... для хранения в Git.
     */
    public String encrypt(String plainText) {
        log.debug("Encrypting value with Vault Transit key={}", keyName);
        String plainBase64 = Base64.getEncoder().encodeToString(plainText.getBytes(StandardCharsets.UTF_8));
        String cipherText = call("encrypt", Map.of("plaintext", plainBase64), "ciphertext");
        return PREFIX + cipherText;
    }

    /**
     * Расшифровывает ссылку формата vault-transit:... через Vault Transit и декодирует исходную строку из Base64.
     */
    private String decrypt(String reference) {
        log.debug("Decrypting value with Vault Transit key={}", keyName);
        String cipherText = reference.substring(PREFIX.length());
        String plainBase64 = call("decrypt", Map.of("ciphertext", cipherText), "plaintext");
        return new String(Base64.getDecoder().decode(plainBase64), StandardCharsets.UTF_8);
    }

    /**
     * Выполняет POST-запрос к Vault Transit API для операции шифрования или расшифровки и извлекает целевое поле ответа.
     */
    private String call(String operation, Map<String, String> body, String responseField) {
        if (token.isBlank()) {
            log.error("Vault Transit request rejected because token is not configured operation={} key={}",
                    operation, keyName);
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
            log.error("Vault Transit request interrupted operation={} key={}", operation, keyName, e);
            throw new IllegalStateException("Vault transit " + operation + " was interrupted", e);
        } catch (Exception e) {
            log.error("Failed to call Vault Transit operation={} key={}", operation, keyName, e);
            throw new IllegalStateException("Failed to call Vault transit " + operation, e);
        }

        if (response.statusCode() != 200) {
            log.error("Vault Transit returned non-OK status operation={} key={} status={}",
                    operation, keyName, response.statusCode());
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
            log.error("Failed to parse Vault Transit response operation={} key={}", operation, keyName, e);
            throw new IllegalStateException("Failed to parse Vault transit " + operation + " response", e);
        }
    }

    /**
     * Обрезает строку до безопасной длины для включения в текст сообщения об ошибке.
     */
    private String truncate(String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= 200 ? value : value.substring(0, 200) + "...";
    }
}
