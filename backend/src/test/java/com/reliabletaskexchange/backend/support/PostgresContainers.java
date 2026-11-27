package com.reliabletaskexchange.backend.support;

import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** Отдельный PostgreSQL для тестов, которым нужен собственный жизненный цикл БД (restart, upgrade). */
public final class PostgresContainers {

    private PostgresContainers() {
    }

    public static PostgreSQLContainer backend() {
        return new PostgreSQLContainer(DockerImageName.parse(PostgresTestcontainersConfiguration.IMAGE)
                .asCompatibleSubstituteFor("postgres"))
                .withDatabaseName("backend")
                .withUsername("backend")
                .withPassword("backend-test");
    }
}
