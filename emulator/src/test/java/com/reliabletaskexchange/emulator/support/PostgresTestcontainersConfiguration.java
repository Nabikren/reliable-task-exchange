package com.reliabletaskexchange.emulator.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** Отдельный PostgreSQL эмулятора той же версии, что и в docker-compose.yml. */
@TestConfiguration(proxyBeanMethods = false)
public class PostgresTestcontainersConfiguration {

    static final String IMAGE = System.getProperty("testcontainers.postgres.image", "postgres:17.12-alpine");

    @Bean
    @ServiceConnection
    PostgreSQLContainer emulatorPostgres() {
        return new PostgreSQLContainer(DockerImageName.parse(IMAGE).asCompatibleSubstituteFor("postgres"))
                .withDatabaseName("emulator")
                .withUsername("emulator")
                .withPassword("emulator-test");
    }
}
