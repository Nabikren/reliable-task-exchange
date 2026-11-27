package com.reliabletaskexchange.backend;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.reliabletaskexchange.backend.support.PostgresContainers;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * V4 применяется поверх реальной схемы C03 (V1..V3) с существующими заданиями, outbox, попытками и
 * операторскими действиями; запаркованная доставка становится открытым инцидентом; {@code flyway validate}.
 */
@Testcontainers
class ResultSchemaUpgradeIT {

    @Container
    static final PostgreSQLContainer POSTGRES = PostgresContainers.backend();

    private static final String PARKED = "00000000-0000-0000-0000-0000000000a1";
    private static final String PARKED_BK = "00000000-0000-0000-0000-0000000000b1";
    private static final String ACKED = "00000000-0000-0000-0000-0000000000a2";
    private static final String ACKED_BK = "00000000-0000-0000-0000-0000000000b2";

    @BeforeEach
    void cleanSchema() throws Exception {
        execute("drop schema public cascade; create schema public");
    }

    @Test
    void v4UpgradesC03SchemaWithExistingRowsAndValidates() throws Exception {
        assertThat(flyway("3").migrate().migrationsExecuted).isEqualTo(3);
        String v3Checksum = query("select checksum from flyway_schema_history where version = '3'");
        for (String[] t : new String[][] {{PARKED, PARKED_BK, "DELIVERY_PROBLEM", "PARKED"},
                {ACKED, ACKED_BK, "DELIVERY_ACCEPTED", "ACKNOWLEDGED"}}) {
            execute("insert into task (task_id, business_key, initiator_id, title, description, status, created_at,"
                    + " updated_at) values ('" + t[0] + "', '" + t[1] + "', 1, 'C03 task', 'D', '" + t[2] + "',"
                    + " '2026-11-01T10:00:00Z', '2026-11-01T10:05:00Z')");
            execute("insert into task_outbox (task_id, business_key, message_type, schema_version, payload, status,"
                    + " available_at, created_at, updated_at, attempt_count, acknowledged_at) values ('" + t[0] + "', '"
                    + t[1] + "', 'TASK_DELIVERY', 1, '{}', '" + t[3] + "', '2026-11-01T10:00:00Z',"
                    + " '2026-11-01T10:00:00Z', '2026-11-01T10:05:00Z', 1, "
                    + (t[3].equals("ACKNOWLEDGED") ? "'2026-11-01T10:05:00Z'" : "null") + ")");
        }
        execute("insert into task_operator_action (operator_id, idempotency_key, action_type, task_id,"
                + " fingerprint_version, request_fingerprint, reason, previous_status, scheduled_at, created_at)"
                + " values (2, 'old-key', 'MANUAL_RETRY', '" + PARKED + "', 1, repeat('a', 64), 'Старый повтор',"
                + " 'PARKED', now(), now())");

        MigrateResult upgrade = flyway("4").migrate();

        assertThat(upgrade.migrationsExecuted).isEqualTo(1);
        assertThat(upgrade.targetSchemaVersion).isEqualTo("4");
        flyway("4").validate();
        assertThat(query("select checksum from flyway_schema_history where version = '3'")).isEqualTo(v3Checksum);
        assertThat(query("select string_agg(task_id::text || ':' || generation || ':' || state || ':' || open_reason,"
                + " ',') from task_incident")).isEqualTo(PARKED + ":1:OPEN:DELIVERY_PARKED");
        assertThat(query("select action_type || '/' || coalesce(incident_id::text, '-') from task_operator_action"))
                .isEqualTo("MANUAL_RETRY/-");
        assertThat(query("select count(*) from task_result_state")).isEqualTo("0");

        // Новые инварианты на уровне БД.
        assertThatThrownBy(() -> execute("insert into task_incident (task_id, generation, state, open_reason, opened_at)"
                + " values ('" + PARKED + "', 2, 'OPEN', 'DELIVERY_PARKED', now())"))
                .hasMessageContaining("task_incident_open_uk");
        assertThatThrownBy(() -> execute("update task_incident set state = 'RESOLVED_WITHOUT_RESULT', closed_at = now(),"
                + " close_code = 'X'")).hasMessageContaining("task_incident_resolution_check");
        execute("update task_incident set state = 'AUTO_CLOSED', closed_at = now(), close_code = 'DELIVERY_ACCEPTED'");
        assertThatThrownBy(() -> execute("update task_incident set close_code = 'OTHER'"))
                .hasMessageContaining("already closed");
        assertThatThrownBy(() -> execute("insert into task_operator_action (operator_id, idempotency_key, action_type,"
                + " task_id, fingerprint_version, request_fingerprint, reason, previous_status, scheduled_at,"
                + " created_at) values (2, 'k2', 'RESOLVE_WITHOUT_RESULT', '" + PARKED + "', 1, repeat('b', 64), 'r',"
                + " 'PARKED', now(), now())")).hasMessageContaining("task_operator_action_incident_check");
        assertThatThrownBy(() -> execute("insert into task_audit_event (task_id, event_type, actor_role, occurred_at)"
                + " values ('" + ACKED + "', 'TASK_COMPLETED', 'SYSTEM', now())"))
                .hasMessageContaining("task_audit_event_type_check");
        assertThat(query("select count(*) from information_schema.columns where table_schema = 'public'"
                + " and data_type = 'timestamp without time zone' and table_name like 'task%'")).isEqualTo("0");
        assertThat(flyway("4").migrate().migrationsExecuted).isZero();
    }

    @Test
    void v5UpgradesC05SchemaWithResultIncidentAndReconciliationRows() throws Exception {
        assertThat(flyway("4").migrate().migrationsExecuted).isEqualTo(4);
        String v4Checksum = query("select checksum from flyway_schema_history where version = '4'");
        execute("insert into task (task_id, business_key, initiator_id, title, description, status, created_at,"
                + " updated_at) values ('" + PARKED + "', '" + PARKED_BK + "', 1, 'C05 task', 'D', 'DELIVERY_PROBLEM',"
                + " now(), now())");
        execute("insert into task_result_receipt (arrival_seq, received_at, observed_bytes, body_truncated, body_sha256,"
                + " raw_payload, outcome, http_status, schema_version, message_id, business_key, task_id, result_status,"
                + " external_created_at, details) values (nextval('task_result_arrival_seq'), now(), 2, false,"
                + " repeat('c', 64), '{}'::bytea, 'ACCEPTED', 202, 1, '00000000-0000-0000-0000-0000000000c1', '"
                + PARKED_BK + "', '" + PARKED + "', 'COMPLETED', now(), 'done')");
        execute("insert into task_result_message (message_id, task_id, business_key, fingerprint, result_status,"
                + " external_created_at, details, first_arrival_seq, accepted_at) select message_id, task_id,"
                + " business_key, repeat('d', 64), result_status, external_created_at, details, arrival_seq, now()"
                + " from task_result_receipt");
        execute("insert into task_result_state (task_id, current_message_id, current_arrival_seq, current_result_status,"
                + " confirmed_message_id, confirmed_arrival_seq, confirmed_at, first_accepted_at, updated_at)"
                + " select task_id, message_id, arrival_seq, 'COMPLETED', message_id, arrival_seq, now(), now(), now()"
                + " from task_result_receipt");
        execute("insert into task_incident (task_id, generation, state, open_reason, opened_at, closed_at, close_code)"
                + " values ('" + PARKED + "', 1, 'AUTO_CLOSED', 'DELIVERY_PARKED', now(), now(), 'DELIVERY_ACCEPTED')");
        execute("insert into task_reconciliation_run (run_id, task_id, business_key, operator_id, started_at,"
                + " finished_at, status, local_snapshot, discrepancies) values (gen_random_uuid(), '" + PARKED + "', '"
                + PARKED_BK + "', 2, now(), now(), 'MATCHED', '{}', '[]')");

        MigrateResult upgrade = flyway("5").migrate();

        assertThat(upgrade.migrationsExecuted).isEqualTo(1);
        assertThat(upgrade.targetSchemaVersion).isEqualTo("5");
        flyway("5").validate();
        assertThat(query("select checksum from flyway_schema_history where version = '4'")).isEqualTo(v4Checksum);
        assertThat(query("select (created_by_arrival_seq = (select arrival_seq from task_result_receipt))::text"
                + " from task_result_message")).isEqualTo("true");
        assertThat(query("select count(*) from information_schema.columns where table_name = 'task_result_message'"
                + " and column_name = 'first_arrival_seq'")).isEqualTo("0");
        assertThat(query("select count(*) from task_incident") + "/" + query("select count(*) from task_reconciliation_run"))
                .isEqualTo("1/1");
        assertThatThrownBy(() -> execute("update task_result_state set current_arrival_seq = 999999, version = version + 1"))
                .hasMessageContaining("task_result_state_current_receipt_fk");
        assertThat(flyway("5").migrate().migrationsExecuted).isZero();
    }

    // C05R2 -------------------------------------------------------------------------------------------------

    private static final String[][] LEGACY = {
            // taskId, businessKey, messageId, incident state, confirmed?, opened_at, confirmed_at
            {"00000000-0000-0000-0000-00000000c0a1", "00000000-0000-0000-0000-00000000c0b1",
                    "00000000-0000-0000-0000-00000000c0c1", "OPEN", "yes", "2026-11-01T11:00:00Z", "2026-11-01T12:00:00Z"},
            {"00000000-0000-0000-0000-00000000c0a2", "00000000-0000-0000-0000-00000000c0b2",
                    "00000000-0000-0000-0000-00000000c0c2", "OPEN", "yes", "2026-11-01T13:00:00Z", "2026-11-01T12:30:00Z"},
            {"00000000-0000-0000-0000-00000000c0a3", "00000000-0000-0000-0000-00000000c0b3",
                    "00000000-0000-0000-0000-00000000c0c3", "RESOLVED_WITHOUT_RESULT", "yes", "2026-11-01T11:00:00Z",
                    "2026-11-01T12:00:00Z"},
            {"00000000-0000-0000-0000-00000000c0a4", "00000000-0000-0000-0000-00000000c0b4",
                    "00000000-0000-0000-0000-00000000c0c4", "OPEN", "no", "2026-11-01T11:00:00Z", null},
            {"00000000-0000-0000-0000-00000000c0a5", "00000000-0000-0000-0000-00000000c0b5",
                    "00000000-0000-0000-0000-00000000c0c5", "AUTO_CLOSED", "yes", "2026-11-01T11:00:00Z",
                    "2026-11-01T12:00:00Z"}};

    /** Строки C05 в форме V4 (колонка first_arrival_seq) или V5 (created_by_arrival_seq). */
    private static void insertLegacy(String[] t, String messageArrivalColumn) throws Exception {
        execute("insert into task (task_id, business_key, initiator_id, title, description, status, created_at,"
                + " updated_at) values ('" + t[0] + "', '" + t[1] + "', 1, 'Legacy', 'D', 'DELIVERY_PROBLEM',"
                + " '2026-11-01T10:00:00Z', '2026-11-01T10:00:00Z')");
        if ("yes".equals(t[4])) {
            execute("insert into task_result_receipt (arrival_seq, received_at, observed_bytes, body_truncated,"
                    + " body_sha256, raw_payload, outcome, http_status, schema_version, message_id, business_key,"
                    + " task_id, result_status, external_created_at, details) values (nextval('task_result_arrival_seq'),"
                    + " '" + t[6] + "', 2, false, repeat('c', 64), '{}'::bytea, 'ACCEPTED', 202, 1, '" + t[2] + "', '"
                    + t[1] + "', '" + t[0] + "', 'COMPLETED', '" + t[6] + "', 'done')");
            execute("insert into task_result_message (message_id, task_id, business_key, fingerprint, result_status,"
                    + " external_created_at, details, " + messageArrivalColumn + ", accepted_at) select message_id,"
                    + " task_id, business_key, repeat('d', 64), result_status, external_created_at, details, arrival_seq,"
                    + " received_at from task_result_receipt where message_id = '" + t[2] + "'");
            execute("insert into task_result_state (task_id, current_message_id, current_arrival_seq,"
                    + " current_result_status, confirmed_message_id, confirmed_arrival_seq, confirmed_at,"
                    + " first_accepted_at, updated_at) select task_id, message_id, arrival_seq, 'COMPLETED', message_id,"
                    + " arrival_seq, received_at, received_at, received_at from task_result_receipt where message_id = '"
                    + t[2] + "'");
        }
        String closed = switch (t[3]) {
            case "RESOLVED_WITHOUT_RESULT" -> "'2026-11-01T11:30:00Z', 2, 'Закрыто оператором', 'OPERATOR_RESOLVED'";
            case "AUTO_CLOSED" -> "'2026-11-01T12:00:00Z', null, null, 'DELIVERY_ACCEPTED'";
            default -> "null, null, null, null";
        };
        execute("insert into task_incident (task_id, generation, state, open_reason, opened_at, closed_at, closed_by,"
                + " close_reason, close_code) values ('" + t[0] + "', 1, '" + t[3] + "', 'DELIVERY_PARKED', '" + t[5]
                + "', " + closed + ")");
    }

    private static String incident(String taskId) throws Exception {
        return query("select state || '/' || coalesce(close_code, '-') || '/' || coalesce(closed_by::text, '-') || '/'"
                + " || coalesce(close_reason, '-') || '/' || coalesce(to_char(closed_at at time zone 'UTC',"
                + " 'YYYY-MM-DD\"T\"HH24:MI:SS'), '-') from task_incident where task_id = '" + taskId + "'");
    }

    private static String fingerprintOfUntouchedFacts() throws Exception {
        return query("select string_agg(t.task_id || ':' || t.status || ':' || t.updated_at || ':'"
                + " || coalesce(r.confirmed_message_id::text, '-') || ':' || coalesce(r.version::text, '-'), ','"
                + " order by t.task_id) from task t left join task_result_state r on r.task_id = t.task_id");
    }

    @Test
    void v6ClosesLegacyConfirmedOpenIncidentsAndLeavesOtherStatesAlone() throws Exception {
        assertThat(flyway("4").migrate().migrationsExecuted).isEqualTo(4);
        for (String[] t : LEGACY) {
            insertLegacy(t, "first_arrival_seq");
        }
        String factsBefore = fingerprintOfUntouchedFacts();
        String resolvedBefore = incident(LEGACY[2][0]);
        String autoClosedBefore = incident(LEGACY[4][0]);

        MigrateResult upgrade = flyway(null).migrate();

        assertThat(upgrade.migrationsExecuted).isEqualTo(2);
        assertThat(upgrade.targetSchemaVersion).isEqualTo("6");
        flyway(null).validate();
        // 1: подтверждено + OPEN -> AUTO_CLOSED/EXECUTION_CONFIRMED, closed_at = greatest(opened_at, confirmed_at).
        assertThat(incident(LEGACY[0][0])).isEqualTo("AUTO_CLOSED/EXECUTION_CONFIRMED/-/-/2026-11-01T12:00:00");
        assertThat(incident(LEGACY[1][0])).isEqualTo("AUTO_CLOSED/EXECUTION_CONFIRMED/-/-/2026-11-01T13:00:00");
        for (String[] t : new String[][] {LEGACY[0], LEGACY[1]}) {
            assertThat(query("select count(*) from task_audit_event where task_id = '" + t[0]
                    + "' and event_type = 'INCIDENT_AUTO_CLOSED'")).isEqualTo("1");
            assertThat(query("select details ->> 'previousState' || '/' || (details ->> 'newState') || '/'"
                    + " || (details ->> 'closeCode') || '/' || (details ->> 'messageId') || '/'"
                    + " || (details ->> 'migrationBackfill') || '/' || (details ->> 'generation') || '/'"
                    + " || ((details ->> 'incidentId')::bigint = i.incident_id) || '/'"
                    + " || ((details ->> 'arrivalSeq')::bigint = r.confirmed_arrival_seq) || '/' || e.actor_role"
                    + " from task_audit_event e join task_incident i on i.task_id = e.task_id"
                    + " join task_result_state r on r.task_id = e.task_id"
                    + " where e.task_id = '" + t[0] + "' and e.event_type = 'INCIDENT_AUTO_CLOSED'"))
                    .isEqualTo("OPEN/AUTO_CLOSED/EXECUTION_CONFIRMED/" + t[2] + "/true/1/true/true/SYSTEM");
        }
        // 2: решение оператора не переписывается.
        assertThat(incident(LEGACY[2][0])).isEqualTo(resolvedBefore);
        // 3: без подтверждения инцидент остаётся открытым.
        assertThat(incident(LEGACY[3][0])).startsWith("OPEN/-/");
        // 4: уже закрытый не меняется и не получает аудита.
        assertThat(incident(LEGACY[4][0])).isEqualTo(autoClosedBefore);
        assertThat(query("select count(*) from task_audit_event where task_id in ('" + LEGACY[2][0] + "', '"
                + LEGACY[3][0] + "', '" + LEGACY[4][0] + "')")).isEqualTo("0");
        // Доставка, задание и факт результата не изменились.
        assertThat(fingerprintOfUntouchedFacts()).isEqualTo(factsBefore);
        assertThat(query("select count(*) from task_incident i join task_result_state r on r.task_id = i.task_id"
                + " where i.state = 'OPEN' and r.confirmed_at is not null")).isEqualTo("0");

        // 6: повторный migrate ничего не меняет.
        String incidentsAfter = query("select string_agg(task_id || ':' || state || ':' || coalesce(close_code, '-'),"
                + " ',' order by task_id) from task_incident");
        String auditAfter = query("select count(*) from task_audit_event");
        assertThat(flyway(null).migrate().migrationsExecuted).isZero();
        assertThat(query("select string_agg(task_id || ':' || state || ':' || coalesce(close_code, '-'),"
                + " ',' order by task_id) from task_incident")).isEqualTo(incidentsAfter);
        assertThat(query("select count(*) from task_audit_event")).isEqualTo(auditAfter);
    }

    @Test
    void v6UpgradesExistingV5Database() throws Exception {
        assertThat(flyway("5").migrate().migrationsExecuted).isEqualTo(5);
        insertLegacy(LEGACY[0], "created_by_arrival_seq");

        MigrateResult upgrade = flyway(null).migrate();

        assertThat(upgrade.migrationsExecuted).isEqualTo(1);
        assertThat(upgrade.targetSchemaVersion).isEqualTo("6");
        flyway(null).validate();
        assertThat(incident(LEGACY[0][0])).startsWith("AUTO_CLOSED/EXECUTION_CONFIRMED/");
        assertThat(flyway(null).migrate().migrationsExecuted).isZero();
    }

    private static Flyway flyway(String target) {
        var config = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration");
        if (target != null) {
            config.target(target);
        }
        return config.load();
    }

    private static String query(String sql) throws Exception {
        try (Connection c = connection(); ResultSet rs = c.createStatement().executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static void execute(String sql) throws Exception {
        try (Connection c = connection(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static Connection connection() throws Exception {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
