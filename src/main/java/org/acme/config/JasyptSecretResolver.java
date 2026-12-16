package org.acme.config;

import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jasypt.encryption.pbe.PooledPBEStringEncryptor;
import org.jasypt.encryption.pbe.config.SimpleStringPBEConfig;
import org.jasypt.iv.RandomIvGenerator;
import org.jasypt.salt.RandomSaltGenerator;

import java.util.Optional;

@ApplicationScoped
public class JasyptSecretResolver implements SecretResolver {

    private static final String PREFIX = "ENC(";
    private static final String SUFFIX = ")";

    private final boolean configured;
    private final PooledPBEStringEncryptor encryptor;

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
        } else {
            this.encryptor = null;
        }
    }

    @Override
    public String name() {
        return "jasypt";
    }

    @Override
    public boolean supports(String value) {
        return value != null && value.startsWith(PREFIX) && value.endsWith(SUFFIX) && value.length() > 5;
    }

    @Override
    public String resolve(String value) {
        ensureConfigured();
        String cipherText = value.substring(PREFIX.length(), value.length() - SUFFIX.length());
        return encryptor.decrypt(cipherText);
    }

    public String encrypt(String plainText) {
        ensureConfigured();
        return PREFIX + encryptor.encrypt(plainText) + SUFFIX;
    }

    private void ensureConfigured() {
        if (!configured) {
            throw new IllegalStateException(
                    "Jasypt master password is not configured (config-server.secrets.jasypt.password)");
        }
    }
}