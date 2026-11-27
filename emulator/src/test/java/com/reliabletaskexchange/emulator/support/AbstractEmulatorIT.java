package com.reliabletaskexchange.emulator.support;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Общий контекст интеграционных тестов эмулятора: настоящий HTTP-сервер на случайном порту, реальный PostgreSQL,
 * фоновые исполнитель и отправитель выключены (тики вызываются явно), время — {@link MutableClock}.
 * Один контекст и один контейнер на все наследники.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "rte.emulator.instance-id=emulator-it",
        "rte.emulator.lose-response-hold=3s",
        "rte.emulator.execution.enabled=false",
        "rte.emulator.results.enabled=false",
        "rte.emulator.results.connect-timeout=1s",
        "rte.emulator.results.request-timeout=1s",
        "rte.emulator.results.lease-duration=30s",
        "rte.emulator.results.backoff-base=1s",
        "rte.emulator.results.backoff-cap=1m"})
@Import({PostgresTestcontainersConfiguration.class, AbstractEmulatorIT.TestBeans.class})
public abstract class AbstractEmulatorIT {

    protected static final ResultReceiverStub RECEIVER = new ResultReceiverStub();
    protected static final MutableClock CLOCK = new MutableClock(Instant.parse("2032-01-01T00:00:00Z"));

    @TestConfiguration(proxyBeanMethods = false)
    static class TestBeans {
        @Bean
        @Primary
        MutableClock testClock() {
            return CLOCK;
        }
    }

    @DynamicPropertySource
    static void receiver(DynamicPropertyRegistry registry) {
        registry.add("rte.emulator.results.callback-base-url", () -> RECEIVER.baseUrl().toString());
    }

    @Value("${local.server.port}")
    protected int port;

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected com.reliabletaskexchange.emulator.execution.ExecutionService execution;

    protected EmulatorHttp http;

    @BeforeEach
    void baseSetUp() {
        http = new EmulatorHttp(port);
        RECEIVER.reset();
        CLOCK.advance(Duration.ofDays(1));
        http.post("/api/control/fault-plan/reset", "", Duration.ofSeconds(10));
        // Принятые, но не исполненные операции предыдущих тестов исполняются заранее.
        while (execution.executeNext().isPresent()) {
            // drain
        }
        // Отправки предыдущих тестов не должны попадать в тик этого теста.
        jdbc.update("update ext_result_send_attempt set outcome = 'ABANDONED', finished_at = started_at"
                + " where outcome = 'IN_PROGRESS'");
        jdbc.update("update ext_result_dispatch set state = 'DELIVERED', delivered_at = created_at, lease_token = null,"
                + " locked_by = null, locked_until = null, parked_at = null where state <> 'DELIVERED'");
    }

    protected long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }
}
