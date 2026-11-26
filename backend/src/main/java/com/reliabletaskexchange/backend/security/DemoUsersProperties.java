package com.reliabletaskexchange.backend.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Демонстрационные учётные записи выключены по умолчанию. Их включают явно только в dev-окружении
 * (docker-compose, тесты) через {@code RTE_DEMO_USERS_ENABLED=true}.
 */
@ConfigurationProperties(prefix = "rte.security.demo-users")
public record DemoUsersProperties(boolean enabled) {
}
