package com.reliabletaskexchange.backend.delivery;

import static org.assertj.core.api.Assertions.assertThat;

import com.reliabletaskexchange.backend.BackendApplication;
import com.reliabletaskexchange.backend.security.CurrentUserResolver.AuthenticatedUser;
import com.reliabletaskexchange.backend.support.ExternalServiceStub;
import com.reliabletaskexchange.backend.support.ExternalServiceStub.Behavior;
import com.reliabletaskexchange.backend.support.PostgresContainers;
import com.reliabletaskexchange.backend.task.TaskInput;
import com.reliabletaskexchange.backend.task.TaskService;
import com.reliabletaskexchange.backend.user.Role;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Расписание повтора и история попыток переживают полный перезапуск приложения: два независимых запуска
 * Spring Boot над одной PostgreSQL. Планировщик выключен, тик вызывается явно.
 */
@Testcontainers
class DeliveryRestartIT {

    @Container
    static final PostgreSQLContainer POSTGRES = PostgresContainers.backend();
    static final ExternalServiceStub STUB = new ExternalServiceStub();

    @AfterAll
    static void stopStub() {
        STUB.close();
    }

    @Test
    void pendingScheduleAndAttemptHistorySurviveRestart() throws Exception {
        UUID taskId;
        String firstAttempt;
        String availableAt;
        STUB.enqueue(Behavior.status(503));
        try (ConfigurableApplicationContext first = start()) {
            TaskService tasks = first.getBean(TaskService.class);
            taskId = tasks.create(new AuthenticatedUser(1, "initiator", Role.INITIATOR), "restart-delivery",
                    new TaskInput("Рестарт доставки", "D")).task().taskId();
            first.getBean(DeliveryWorker.class).tick();
            firstAttempt = scalar("select attempt_id::text from task_delivery_attempt where task_id = '" + taskId + "'");
            availableAt = scalar("select available_at::text from task_outbox where task_id = '" + taskId + "'");
            assertThat(scalar("select status from task_outbox where task_id = '" + taskId + "'")).isEqualTo("PENDING");
        }

        assertThat(scalar("select available_at::text from task_outbox where task_id = '" + taskId + "'"))
                .isEqualTo(availableAt);
        assertThat(scalar("select outcome || ':' || coalesce(http_status::text, '') from task_delivery_attempt"
                + " where task_id = '" + taskId + "'")).isEqualTo("RETRYABLE_ERROR:503");

        Thread.sleep(5); // backoff base в этом тесте — 1 мс
        try (ConfigurableApplicationContext second = start()) {
            second.getBean(DeliveryWorker.class).tick();
        }

        assertThat(scalar("select status from task_outbox where task_id = '" + taskId + "'")).isEqualTo("ACKNOWLEDGED");
        assertThat(scalar("select status from task where task_id = '" + taskId + "'")).isEqualTo("DELIVERY_ACCEPTED");
        assertThat(scalar("select string_agg(outcome, ',' order by attempt_number) from task_delivery_attempt"
                + " where task_id = '" + taskId + "'")).isEqualTo("RETRYABLE_ERROR,ACKNOWLEDGED");
        assertThat(scalar("select count(distinct attempt_id) from task_delivery_attempt where task_id = '" + taskId + "'"))
                .isEqualTo("2");
        assertThat(STUB.received()).hasSize(2);
        assertThat(STUB.received().get(0).json("$.attemptId")).isEqualTo(firstAttempt);
        assertThat(STUB.received().get(1).json("$.attemptId")).isNotEqualTo(firstAttempt);
        assertThat(STUB.received().get(1).json("$.businessKey")).isEqualTo(STUB.received().get(0).json("$.businessKey"));
    }

    private static ConfigurableApplicationContext start() {
        return new SpringApplicationBuilder(BackendApplication.class).run(
                "--server.port=0",
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(),
                "--rte.delivery.enabled=false",
                "--rte.delivery.external-base-url=" + STUB.baseUrl(),
                "--rte.delivery.backoff.base=1ms",
                "--rte.delivery.backoff.cap=1ms",
                "--rte.delivery.batch-size=1", // один тик — одна попытка
                "--LOG_FORMAT=json");
    }

    private static String scalar(String sql) throws Exception {
        try (Connection c = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
                ResultSet rs = c.createStatement().executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }
}
