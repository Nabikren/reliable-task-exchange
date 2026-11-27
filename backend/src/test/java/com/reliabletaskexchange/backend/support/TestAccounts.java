package com.reliabletaskexchange.backend.support;

import com.reliabletaskexchange.backend.user.Role;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * Изолированные тестовые учётки: каждый тест создаёт собственных пользователей, поэтому проверки счётчиков
 * не зависят от порядка тестов и общих данных. Используется только в тестовых Spring-контекстах.
 */
public final class TestAccounts {

    public static final String PASSWORD = "test-only-password";

    private final JdbcTemplate jdbc;
    private final String passwordHash;

    public TestAccounts(JdbcTemplate jdbc, PasswordEncoder encoder) {
        this.jdbc = jdbc;
        this.passwordHash = encoder.encode(PASSWORD);
    }

    public String create(Role role) {
        String username = role.name().toLowerCase() + "-" + UUID.randomUUID().toString().substring(0, 12);
        jdbc.update("""
                insert into demo_user (id, username, password_hash, role, display_name)
                select coalesce(max(id), 0) + 1, ?, ?, ?, 'Тестовый пользователь' from demo_user
                """, username, passwordHash, role.name());
        return username;
    }

    public long id(String username) {
        return jdbc.queryForObject("select id from demo_user where username = ?", Long.class, username);
    }

    /** Число строк каждой таблицы C02, принадлежащих инициатору: task / idempotency / audit / outbox. */
    public RowCounts counts(String username) {
        long id = id(username);
        return new RowCounts(
                count("select count(*) from task where initiator_id = ?", id),
                count("select count(*) from task_idempotency where initiator_id = ?", id),
                count("select count(*) from task_audit_event e join task t on t.task_id = e.task_id"
                        + " where t.initiator_id = ?", id),
                count("select count(*) from task_outbox o join task t on t.task_id = o.task_id"
                        + " where t.initiator_id = ?", id));
    }

    private long count(String sql, long id) {
        return jdbc.queryForObject(sql, Long.class, id);
    }

    public record RowCounts(long tasks, long idempotency, long audit, long outbox) {

        public static RowCounts of(long each) {
            return new RowCounts(each, each, each, each);
        }
    }
}
