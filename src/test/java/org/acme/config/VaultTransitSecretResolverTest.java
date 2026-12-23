package org.acme.config;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Тесты резолвера секретов Vault Transit")
class VaultTransitSecretResolverTest {

    private static final String PLAIN = "секретное-значение";
    private static final String CIPHER = "vault:v1:stub-ciphertext";

    private HttpServer server;
    private String address;
    private final AtomicInteger decryptCalls = new AtomicInteger();

    @BeforeEach
    void startStubVault() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/transit/encrypt/itone-config", exchange -> {
            String body = "{\"data\":{\"ciphertext\":\"" + CIPHER + "\"}}";
            respond(exchange, body);
        });
        server.createContext("/v1/transit/decrypt/itone-config", exchange -> {
            decryptCalls.incrementAndGet();
            String plainBase64 = Base64.getEncoder().encodeToString(PLAIN.getBytes(StandardCharsets.UTF_8));
            String body = "{\"data\":{\"plaintext\":\"" + plainBase64 + "\"}}";
            respond(exchange, body);
        });
        server.start();
        address = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopStubVault() {
        server.stop(0);
    }

    private void respond(com.sun.net.httpserver.HttpExchange exchange, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private VaultTransitSecretResolver resolver(String token) {
        return new VaultTransitSecretResolver(
                address,
                Optional.ofNullable(token),
                Optional.empty(),
                "itone-config",
                JsonMapper.builder().build());
    }

    @Test
    @DisplayName("Шифрует значение в ссылку vault-transit и успешно расшифровывает её")
    void encryptsToReferenceAndDecryptsIt() {
        VaultTransitSecretResolver resolver = resolver("test-token");

        String reference = resolver.encrypt(PLAIN);

        assertEquals("vault-transit:" + CIPHER, reference);
        assertTrue(resolver.supports(reference));
        assertEquals(PLAIN, resolver.resolve(reference));
    }

    @Test
    @DisplayName("Кэширует расшифрованные значения и не повторяет запросы в Vault")
    void cachesResolvedValues() {
        VaultTransitSecretResolver resolver = resolver("test-token");
        String reference = resolver.encrypt(PLAIN);

        resolver.resolve(reference);
        resolver.resolve(reference);

        assertEquals(1, decryptCalls.get());
    }

    @Test
    @DisplayName("Игнорирует неподдерживаемые форматы значений и null")
    void ignoresOtherFormats() {
        VaultTransitSecretResolver resolver = resolver("test-token");

        assertFalse(resolver.supports("plain-value"));
        assertFalse(resolver.supports("vault:secret/data/itone/common#db_password"));
        assertFalse(resolver.supports("ENC(anything)"));
        assertFalse(resolver.supports(null));
    }

    @Test
    @DisplayName("Выбрасывает понятную ошибку при отсутствии токена Vault")
    void failsClearlyWhenTokenIsMissing() {
        RuntimeException error = assertThrows(IllegalStateException.class,
                () -> resolver(null).encrypt(PLAIN));

        assertTrue(error.getMessage().contains("Vault token"));
    }
}
