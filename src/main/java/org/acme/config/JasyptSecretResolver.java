package org.acme.config;

import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jasypt.encryption.pbe.PooledPBEStringEncryptor;
import org.jasypt.encryption.pbe.config.SimpleStringPBEConfig;
import org.jasypt.iv.RandomIvGenerator;
import org.jasypt.salt.RandomSaltGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Optional;

/**
 * Резолвер секретов на основе Jasypt для шифрования и расшифровки значений в формате ENC(...).
 */
@ApplicationScoped
public class JasyptSecretResolver implements SecretResolver {

    private static final Logger log = LoggerFactory.getLogger(JasyptSecretResolver.class);
    private static final String PREFIX = "ENC(";
    private static final String SUFFIX = ")";

    private final boolean configured;
    private final PooledPBEStringEncryptor encryptor;

    /**
     * Создаёт и настраивает шифратор Jasypt при наличии мастер-пароля в конфигурации.
     */
    public JasyptSecretResolver(
            @ConfigProperty(name = "sys-config-server.secrets.jasypt.password") Optional<String> password,
            @ConfigProperty(name = "sys-config-server.secrets.jasypt.algorithm", defaultValue = "PBEWithHMACSHA512AndAES_256") String algorithm) {
        String masterPassword = password.orElse("");
        this.configured = !masterPassword.isBlank();

        if (this.configured) {
            SimpleStringPBEConfig config = new SimpleStringPBEConfig();
            config.setPassword(masterPassword);
            config.setAlgorithm(algorithm);
            config.setKeyObtentionIterations("1000");
            config.setPoolSize("2");
            config.setSaltGenerator(new RandomSaltGenerator());
            config.setIvGenerator(new RandomIvGenerator());
            config.setStringOutputType("base64");

            this.encryptor = new PooledPBEStringEncryptor();
            this.encryptor.setConfig(config);
            log.info("Initialized Jasypt secret resolver algorithm={}", algorithm);
        } else {
            this.encryptor = null;
            log.warn("Jasypt secret resolver disabled because master password is not configured");
        }
    }

    /**
     * Возвращает имя стратегии резолвера Jasypt.
     */
    @Override
    public String name() {
        return "jasypt";
    }

    /**
     * Проверяет, обёрнуто ли значение в формат ENC(...) с непустым шифртекстом.
     */
    @Override
    public boolean supports(String value) {
        return value != null && value.startsWith(PREFIX) && value.endsWith(SUFFIX) && value.length() > 5;
    }

    /**
     * Расшифровывает значение формата ENC(...) с помощью настроенного шифратора Jasypt.
     */
    @Override
    public String resolve(String value) {
        ensureConfigured();
        String cipherText = value.substring(PREFIX.length(), value.length() - SUFFIX.length());
        log.debug("Decrypting secret using Jasypt");
        try {
            return encryptor.decrypt(cipherText);
        } catch (RuntimeException e) {
            log.error("Failed to decrypt Jasypt secret", e);
            throw e;
        }
    }

    /**
     * Шифрует исходную строку и возвращает значение в формате ENC(...).
     */
    public String encrypt(String plainText) {
        ensureConfigured();
        log.debug("Encrypting value using Jasypt");
        try {
            return PREFIX + encryptor.encrypt(plainText) + SUFFIX;
        } catch (RuntimeException e) {
            log.error("Failed to encrypt value using Jasypt", e);
            throw e;
        }
    }

    /**
     * Проверяет, что мастер-пароль Jasypt задан, иначе выбрасывает исключение состояния.
     */
    private void ensureConfigured() {
        if (!configured) {
            log.error("Jasypt operation rejected because master password is not configured");
            throw new IllegalStateException(
                    "Jasypt master password is not configured (config-server.secrets.jasypt.password)");
        }
    }
}
