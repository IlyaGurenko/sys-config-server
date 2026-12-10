package org.acme.config;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JasyptSecretResolverTest {

    @Test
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
    void failsClearlyWhenMasterPasswordIsMissing() {
        JasyptSecretResolver resolver = new JasyptSecretResolver(Optional.empty(), "PBEWithHMACSHA512AndAES_256");

        RuntimeException error = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class,
                () -> resolver.resolve("ENC(anything)"));

        assertTrue(error.getMessage().contains("Jasypt master password"));
    }
}
