package org.acme.dto;

import java.util.Map;
/**
 * DTO ответа REST API: отдаёт имя приложения, профиль, версию (хэш коммита) и итоговые свойства.
 */
public record ConfigResponse(
        String application,
        String profile,
        String version,
        Map<String, String> properties
) {}