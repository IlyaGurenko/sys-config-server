package org.acme.dto;

import java.util.Map;

/**
 * Ответ REST API с конфигурацией, содержащий имя приложения, профиль, версию коммита и итоговые свойства.
 */
public record ConfigResponse(
        String application,
        String profile,
        String version,
        Map<String, String> properties
) {}
