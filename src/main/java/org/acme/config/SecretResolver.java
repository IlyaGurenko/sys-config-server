package org.acme.config;


public interface SecretResolver {

    /**
     * Имя стратегии ("vault", "jasypt"), сопоставляется с config-server.secrets.mode.
     */
    String name();

    /**
     * Проверяет, подходит ли формат значения для данного резолвера.
     */
    boolean supports(String value);

    /**
     * Возвращает расшифрованное значение.
     */
    String resolve(String value);

    /**
     * Сброс внутреннего кэша (вызывается при git sync / refresh).
     */
    default void clearCache() {
    }
}