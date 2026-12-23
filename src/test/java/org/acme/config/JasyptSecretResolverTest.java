package org.acme.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("Тесты резолвера секретов Jasypt")
class JasyptSecretResolverTest {

    @Test
    @DisplayName("Шифрует и расшифровывает значения в формате ENC(...)")
    void encryptsAndDecryptsValues() {
        JasyptSecretResolver resolver = new JasyptSecretResolver(
                Optional.of("test-master-password"),
                "PBEWithHMACSHA512AndAES_256");

        String encrypted = resolver.encrypt("секретное-значение");

        assertTrue(resolver.supports(encrypted));
        assertEquals("секретное-значение", resolver.resolve(encrypted));
        assertFalse(resolver.supports("plain-value"));
        assertFalse(resolver.supports(null));
    }

    @Test
    @DisplayName("Выбрасывает понятную ошибку при отсутствии мастер-пароля Jasypt")
    void failsClearlyWhenMasterPasswordIsMissing() {
        JasyptSecretResolver resolver = new JasyptSecretResolver(Optional.empty(), "PBEWithHMACSHA512AndAES_256");

        RuntimeException error = assertThrows(
                IllegalStateException.class,
                () -> resolver.resolve("ENC(anything)"));

        assertTrue(error.getMessage().contains("Jasypt master password"));
    }
}
