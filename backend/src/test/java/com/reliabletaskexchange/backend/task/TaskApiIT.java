package com.reliabletaskexchange.backend.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.reliabletaskexchange.backend.support.PostgresTestcontainersConfiguration;
import com.reliabletaskexchange.backend.support.TestAccounts;
import com.reliabletaskexchange.backend.support.TestAccounts.RowCounts;
import com.reliabletaskexchange.backend.user.Role;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Идемпотентное создание, владение, роли, валидация, пагинация и атомарность на реальном PostgreSQL.
 * Отдельное свойство {@code rte.test.suite} даёт собственный контекст и собственный контейнер БД.
 */
@SpringBootTest(properties = {"rte.security.demo-users.enabled=true", "rte.test.suite=task-api"})
@AutoConfigureMockMvc
@Import(PostgresTestcontainersConfiguration.class)
class TaskApiIT {

    private static final String TASKS = "/api/initiator/tasks";
    private static final String PROBLEM_JSON = "application/problem+json";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PasswordEncoder passwordEncoder;

    private TestAccounts accounts;
    private String initiator;

    @BeforeEach
    void setUp() {
        accounts = new TestAccounts(jdbc, passwordEncoder);
        initiator = accounts.create(Role.INITIATOR);
    }

    // --- создание и идемпотентность -------------------------------------------------------------------

    @Test
    void createReturns201WithLocationAndOwnerFromAuthentication() throws Exception {
        String foreignOwner = accounts.create(Role.INITIATOR);
        String spoofedTaskId = UUID.randomUUID().toString();
        String body = """
                {"title": "  Сверить остатки  ", "description": "Склад №3", "initiatorId": %d, "taskId": "%s"}
                """.formatted(accounts.id(foreignOwner), spoofedTaskId);

        MvcResult result = submit(initiator, key(), body)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "false"))
                .andExpect(jsonPath("$.replayed").value(false))
                .andExpect(jsonPath("$.task.title").value("Сверить остатки"))
                .andExpect(jsonPath("$.task.description").value("Склад №3"))
                .andExpect(jsonPath("$.task.status").value("PENDING_DELIVERY"))
                .andExpect(jsonPath("$.task.businessKey").doesNotExist())
                .andReturn();

        String taskId = taskId(result);
        assertThat(result.getResponse().getHeader("Location")).endsWith(TASKS + "/" + taskId);
        assertThat(taskId).isNotEqualTo(spoofedTaskId);

        var row = jdbc.queryForMap("select initiator_id, business_key, status, created_at = updated_at as same_time"
                + " from task where task_id = ?::uuid", taskId);
        assertThat(row.get("initiator_id")).isEqualTo(accounts.id(initiator));
        assertThat(row.get("business_key").toString()).isNotEqualTo(taskId);
        assertThat(row.get("status")).isEqualTo("PENDING_DELIVERY");
        assertThat(row.get("same_time")).isEqualTo(true);
        assertThat(accounts.counts(initiator)).isEqualTo(RowCounts.of(1));
        assertThat(accounts.counts(foreignOwner)).isEqualTo(RowCounts.of(0));

        mvc.perform(get(TASKS + "/" + taskId).with(auth(initiator)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.taskId").value(taskId))
                .andExpect(jsonPath("$.title").value("Сверить остатки"));
    }

    @Test
    void createWritesExactlyOneOutboxRowAndOneCreatedAuditEvent() throws Exception {
        String taskId = taskId(submit(initiator, key(), payload("Outbox", "Одна запись")).andReturn());

        var outbox = jdbc.queryForMap("""
                select o.status, o.message_type, o.schema_version, o.available_at = o.created_at as immediate,
                       o.business_key = t.business_key as same_bk, o.payload ->> 'businessKey' = t.business_key::text as payload_bk,
                       o.payload ->> 'title' as title, (o.payload ->> 'schemaVersion')::int as payload_version
                from task_outbox o join task t on t.task_id = o.task_id where o.task_id = ?::uuid""", taskId);
        assertThat(outbox).containsEntry("status", "PENDING").containsEntry("message_type", "TASK_DELIVERY")
                .containsEntry("immediate", true).containsEntry("same_bk", true).containsEntry("payload_bk", true)
                .containsEntry("title", "Outbox").containsEntry("payload_version", 1);
        assertThat(((Number) outbox.get("schema_version")).intValue()).isEqualTo(1);

        var audit = jdbc.queryForList("select event_type, actor_user_id, actor_role from task_audit_event"
                + " where task_id = ?::uuid", taskId);
        assertThat(audit).hasSize(1);
        assertThat(audit.getFirst()).containsEntry("event_type", "TASK_CREATED")
                .containsEntry("actor_user_id", accounts.id(initiator)).containsEntry("actor_role", "INITIATOR");
    }

    @Test
    void replayOfSameRequestReturnsSameTaskWithoutNewRows() throws Exception {
        String key = key();
        MvcResult first = submit(initiator, key, payload("Повтор", "Тот же submit"))
                .andExpect(status().isCreated()).andReturn();
        String taskId = taskId(first);
        String businessKey = businessKey(taskId);

        // Тот же ключ и то же содержимое после нормализации (пробелы по краям, CRLF) — повтор.
        submit(initiator, "  " + key + " ", payload("  Повтор ", "Тот же submit\r\n"))
                .andExpect(status().isOk())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(header().string("Location", endsWith(TASKS + "/" + taskId)))
                .andExpect(jsonPath("$.replayed").value(true))
                .andExpect(jsonPath("$.task.taskId").value(taskId))
                .andExpect(jsonPath("$.task.createdAt").value(JsonPath.<String>read(
                        first.getResponse().getContentAsString(), "$.task.createdAt")));

        assertThat(businessKey(taskId)).isEqualTo(businessKey);
        assertThat(accounts.counts(initiator)).isEqualTo(RowCounts.of(1));
    }

    @Test
    void sameKeyWithDifferentPayloadIsRejectedWithStableCode() throws Exception {
        String key = key();
        submit(initiator, key, payload("Первое", "Описание")).andExpect(status().isCreated());

        submit(initiator, key, payload("Первое", "Другое описание"))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"))
                .andExpect(jsonPath("$.status").value(409));
        submit(initiator, key, payload("Второе", "Описание"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));

        assertThat(accounts.counts(initiator)).isEqualTo(RowCounts.of(1));
    }

    @Test
    void samePayloadWithDifferentKeysCreatesIndependentTasks() throws Exception {
        String a = taskId(submit(initiator, key(), payload("Одинаковое", "Совпадает")).andExpect(status().isCreated())
                .andReturn());
        String b = taskId(submit(initiator, key(), payload("Одинаковое", "Совпадает")).andExpect(status().isCreated())
                .andReturn());

        assertThat(a).isNotEqualTo(b);
        assertThat(businessKey(a)).isNotEqualTo(businessKey(b));
        assertThat(accounts.counts(initiator)).isEqualTo(RowCounts.of(2));
    }

    @Test
    void idempotencyKeyIsScopedToInitiator() throws Exception {
        String other = accounts.create(Role.INITIATOR);
        String sharedKey = "shared-" + UUID.randomUUID();

        String mine = taskId(submit(initiator, sharedKey, payload("A", "B")).andExpect(status().isCreated())
                .andReturn());
        String theirs = taskId(submit(other, sharedKey, payload("A", "B")).andExpect(status().isCreated())
                .andReturn());
        // У второго инициатора другой payload с тем же ключом не конфликтует с первым.
        String third = accounts.create(Role.INITIATOR);
        submit(third, sharedKey, payload("Другое", "Содержимое")).andExpect(status().isCreated());

        assertThat(mine).isNotEqualTo(theirs);
        assertThat(accounts.counts(initiator)).isEqualTo(RowCounts.of(1));
        assertThat(accounts.counts(other)).isEqualTo(RowCounts.of(1));
        assertThat(accounts.counts(third)).isEqualTo(RowCounts.of(1));
    }

    // --- валидация -----------------------------------------------------------------------------------

    @Test
    void idempotencyKeyIsValidated() throws Exception {
        mvc.perform(post(TASKS).with(auth(initiator)).contentType(MediaType.APPLICATION_JSON)
                        .content(payload("T", "D")))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors[0].field").value("Idempotency-Key"))
                .andExpect(jsonPath("$.errors[0].code").value("REQUIRED"));
        expectViolation(submit(initiator, "   ", payload("T", "D")), "Idempotency-Key", "BLANK");
        expectViolation(submit(initiator, "k".repeat(129), payload("T", "D")), "Idempotency-Key", "TOO_LONG");
        expectViolation(submit(initiator, "a b", payload("T", "D")), "Idempotency-Key", "INVALID_CHARACTERS");
        submit(initiator, "k".repeat(124) + UUID.randomUUID().toString().substring(0, 4), payload("T", "D"))
                .andExpect(status().isCreated());

        assertThat(accounts.counts(initiator)).isEqualTo(RowCounts.of(1));
    }

    @Test
    void titleAndDescriptionAreRequiredTrimmedAndBounded() throws Exception {
        expectViolation(submit(initiator, key(), payload("   ", "D")), "title", "BLANK");
        expectViolation(submit(initiator, key(), payload("T", " \n\t ")), "description", "BLANK");
        expectViolation(submit(initiator, key(), "{\"description\": \"D\"}"), "title", "REQUIRED");
        expectViolation(submit(initiator, key(), "{\"title\": \"T\"}"), "description", "REQUIRED");
        expectViolation(submit(initiator, key(), payload("x".repeat(201), "D")), "title", "TOO_LONG");
        expectViolation(submit(initiator, key(), payload("T", "x".repeat(4001))), "description", "TOO_LONG");
        expectViolation(submit(initiator, key(), payload("A\\u0000B", "D")), "title", "INVALID_CHARACTERS");

        submit(initiator, key(), "{}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors.length()").value(2));
        submit(initiator, key(), "{not json")
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
        mvc.perform(post(TASKS).with(auth(initiator)).header("Idempotency-Key", key())
                        .contentType(MediaType.TEXT_PLAIN).content("title"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"));
        assertThat(accounts.counts(initiator)).isEqualTo(RowCounts.of(0));

        // Границы включительно; длина считается в Unicode code points (эмодзи — один символ).
        String title = "😀" + "Я".repeat(199);
        String description = "😀" + "д".repeat(3999);
        submit(initiator, key(), payload(title, description))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.task.title").value(title))
                .andExpect(jsonPath("$.task.description").value(description));
        assertThat(accounts.counts(initiator)).isEqualTo(RowCounts.of(1));
    }

    // --- владение, роли, представления ---------------------------------------------------------------

    @Test
    void initiatorSeesOnlyOwnTasks() throws Exception {
        String other = accounts.create(Role.INITIATOR);
        String mine = taskId(submit(initiator, key(), payload("Моё", "D")).andReturn());
        String theirs = taskId(submit(other, key(), payload("Чужое", "D")).andReturn());

        mvc.perform(get(TASKS).with(auth(initiator)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalItems").value(1))
                .andExpect(jsonPath("$.items[0].taskId").value(mine));
        mvc.perform(get(TASKS + "/" + theirs).with(auth(initiator)))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("TASK_NOT_FOUND"));
        mvc.perform(get(TASKS + "/" + UUID.randomUUID()).with(auth(initiator)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TASK_NOT_FOUND"));
        mvc.perform(get(TASKS + "/not-a-uuid").with(auth(initiator)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].field").value("taskId"));
    }

    @Test
    void rolesAreEnforcedByServer() throws Exception {
        String operator = accounts.create(Role.OPERATOR);
        String taskId = taskId(submit(initiator, key(), payload("Роли", "D")).andReturn());

        mvc.perform(post(TASKS).header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON)
                .content(payload("T", "D"))).andExpect(status().isUnauthorized());
        mvc.perform(get(TASKS)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/operator/tasks")).andExpect(status().isUnauthorized());
        mvc.perform(post(TASKS).with(httpBasic(initiator, "wrong")).header("Idempotency-Key", key())
                .contentType(MediaType.APPLICATION_JSON).content(payload("T", "D")))
                .andExpect(status().isUnauthorized());

        submit(operator, key(), payload("Оператор", "Не может создавать")).andExpect(status().isForbidden());
        mvc.perform(get(TASKS).with(auth(operator))).andExpect(status().isForbidden());
        mvc.perform(get(TASKS + "/" + taskId).with(auth(operator))).andExpect(status().isForbidden());
        mvc.perform(get("/api/operator/tasks").with(auth(initiator))).andExpect(status().isForbidden());
        mvc.perform(get("/api/operator/tasks/" + taskId).with(auth(initiator))).andExpect(status().isForbidden());
        mvc.perform(get("/api/operator/tasks/" + taskId + "/audit").with(auth(initiator)))
                .andExpect(status().isForbidden());

        assertThat(accounts.counts(operator)).isEqualTo(RowCounts.of(0));
        assertThat(accounts.counts(initiator)).isEqualTo(RowCounts.of(1));
    }

    @Test
    void operatorHasReadOnlyViewWithDeliveryAndAudit() throws Exception {
        String operator = accounts.create(Role.OPERATOR);
        String key = "operator-view-" + UUID.randomUUID();
        String taskId = taskId(submit(initiator, key, payload("Для оператора", "D")).andReturn());
        String businessKey = businessKey(taskId);

        mvc.perform(get("/api/operator/tasks").param("size", "100").with(auth(operator)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.taskId == '" + taskId + "')].businessKey").value(businessKey));
        mvc.perform(get("/api/operator/tasks/" + taskId).with(auth(operator)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.task.taskId").value(taskId))
                .andExpect(jsonPath("$.task.businessKey").value(businessKey))
                .andExpect(jsonPath("$.task.initiator.username").value(initiator))
                .andExpect(jsonPath("$.task.status").value("PENDING_DELIVERY"))
                .andExpect(jsonPath("$.delivery.status").value("PENDING"))
                .andExpect(jsonPath("$.delivery.messageType").value("TASK_DELIVERY"))
                .andExpect(jsonPath("$.delivery.schemaVersion").value(1));
        mvc.perform(get("/api/operator/tasks/" + taskId + "/audit").with(auth(operator)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.events.length()").value(1))
                .andExpect(jsonPath("$.events[0].eventType").value("TASK_CREATED"))
                .andExpect(jsonPath("$.events[0].actor.username").value(initiator))
                .andExpect(jsonPath("$.events[0].actor.role").value("INITIATOR"))
                .andExpect(jsonPath("$.events[0].details.fingerprintVersion").value(1))
                .andExpect(jsonPath("$.events[0].details.idempotencyKeyRef").value(not(key)))
                .andExpect(jsonPath("$.events[0].details.idempotencyKeyRef").isString());
        mvc.perform(get("/api/operator/tasks/" + UUID.randomUUID()).with(auth(operator)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TASK_NOT_FOUND"));
        mvc.perform(post("/api/operator/tasks").with(auth(operator)).contentType(MediaType.APPLICATION_JSON)
                        .content(payload("T", "D")))
                .andExpect(status().isMethodNotAllowed());
    }

    // --- пагинация -----------------------------------------------------------------------------------

    @Test
    void paginationIsDeterministicWithoutGapsOrDuplicates() throws Exception {
        int total = 23;
        for (int i = 0; i < total; i++) {
            submit(initiator, key(), payload("Задание " + i, "D")).andExpect(status().isCreated());
        }
        List<String> expected = jdbc.queryForList("select task_id::text from task where initiator_id = ?"
                + " order by created_at desc, task_id desc", String.class, accounts.id(initiator));

        List<String> collected = new ArrayList<>();
        for (int page = 0; page < 5; page++) {
            MvcResult result = mvc.perform(get(TASKS).param("page", String.valueOf(page)).param("size", "5")
                            .with(auth(initiator)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.page").value(page))
                    .andExpect(jsonPath("$.size").value(5))
                    .andExpect(jsonPath("$.totalItems").value(total))
                    .andExpect(jsonPath("$.totalPages").value(5))
                    .andReturn();
            collected.addAll(JsonPath.read(result.getResponse().getContentAsString(), "$.items[*].taskId"));
        }
        assertThat(collected).hasSize(total).doesNotHaveDuplicates().containsExactlyElementsOf(expected);

        mvc.perform(get(TASKS).param("page", "5").param("size", "5").with(auth(initiator)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(get(TASKS).with(auth(initiator)))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.items.length()").value(20));
        expectViolation(mvc.perform(get(TASKS).param("size", "101").with(auth(initiator))), "size", "OUT_OF_RANGE");
        expectViolation(mvc.perform(get(TASKS).param("size", "0").with(auth(initiator))), "size", "OUT_OF_RANGE");
        expectViolation(mvc.perform(get(TASKS).param("page", "-1").with(auth(initiator))), "page", "OUT_OF_RANGE");
        expectViolation(mvc.perform(get(TASKS).param("page", "x").with(auth(initiator))), "page", "INVALID_FORMAT");
    }

    // --- атомарность и append-only -------------------------------------------------------------------

    @Test
    void failureInsideCreateTransactionLeavesNoPartialRows() throws Exception {
        jdbc.execute("""
                create or replace function rte_test_fail_outbox() returns trigger language plpgsql as $$
                begin
                    if new.payload ->> 'title' like 'ROLLBACK-PROBE%' then
                        raise exception 'injected outbox failure';
                    end if;
                    return new;
                end $$""");
        jdbc.execute("create trigger rte_test_fail_outbox before insert on task_outbox"
                + " for each row execute function rte_test_fail_outbox()");
        String key = key();
        try {
            submit(initiator, key, payload("ROLLBACK-PROBE", "D"))
                    .andExpect(status().isInternalServerError())
                    .andExpect(content().contentTypeCompatibleWith(PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                    .andExpect(jsonPath("$.detail").value("Internal error"));
            assertThat(accounts.counts(initiator)).isEqualTo(RowCounts.of(0));
        } finally {
            jdbc.execute("drop trigger rte_test_fail_outbox on task_outbox");
            jdbc.execute("drop function rte_test_fail_outbox()");
        }

        // Ключ не «сгорел»: после устранения сбоя тот же запрос создаёт задание.
        submit(initiator, key, payload("ROLLBACK-PROBE", "D")).andExpect(status().isCreated());
        assertThat(accounts.counts(initiator)).isEqualTo(RowCounts.of(1));
    }

    @Test
    void auditEventsAreAppendOnlyInPostgres() throws Exception {
        String taskId = taskId(submit(initiator, key(), payload("Аудит", "D")).andReturn());
        long eventId = jdbc.queryForObject("select event_id from task_audit_event where task_id = ?::uuid",
                Long.class, taskId);

        assertDbRejects("update task_audit_event set event_type = 'TASK_CREATED' where event_id = " + eventId,
                "append-only");
        assertDbRejects("update task_audit_event set details = '{}'::jsonb where event_id = " + eventId,
                "append-only");
        assertDbRejects("delete from task_audit_event where event_id = " + eventId, "append-only");
        assertDbRejects("truncate task_audit_event", "append-only");
        assertDbRejects("insert into task_audit_event (task_id, event_type, actor_user_id, actor_role, occurred_at)"
                + " values ('" + taskId + "', 'TASK_CREATED', " + accounts.id(initiator) + ", 'INITIATOR', now())",
                "task_audit_event_created_once_uk");
        assertDbRejects("insert into task_outbox (task_id, business_key, message_type, schema_version, payload,"
                + " status, available_at, created_at) select task_id, business_key, 'TASK_DELIVERY', 1, '{}',"
                + " 'PENDING', now(), now() from task where task_id = '" + taskId + "'", "task_outbox_task_uk");
        assertDbRejects("delete from task where task_id = '" + taskId + "'", "foreign key");

        assertThat(jdbc.queryForObject("select count(*) from task_audit_event where task_id = ?::uuid",
                Long.class, taskId)).isEqualTo(1);
    }

    @Test
    void allC02TimestampsAreTimestamptz() {
        List<String> naive = jdbc.queryForList("""
                select table_name || '.' || column_name from information_schema.columns
                where table_schema = 'public' and data_type = 'timestamp without time zone'
                  and table_name <> 'flyway_schema_history'""", String.class);
        assertThat(naive).isEmpty();
        Long tz = jdbc.queryForObject("""
                select count(*) from information_schema.columns
                where table_schema = 'public' and data_type = 'timestamp with time zone'
                  and table_name in ('task', 'task_idempotency', 'task_audit_event', 'task_outbox')""", Long.class);
        // task.created_at/updated_at, task_idempotency.created_at, task_audit_event.occurred_at,
        // task_outbox.available_at/created_at (+ C03: locked_until/acknowledged_at/updated_at)
        assertThat(tz).isEqualTo(9);
    }

    // --- helpers -------------------------------------------------------------------------------------

    private void assertDbRejects(String sql, String messagePart) {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.execute(sql))
                .hasMessageContaining(messagePart);
    }

    private ResultActions submit(String username, String idempotencyKey, String json) throws Exception {
        return mvc.perform(post(TASKS).with(auth(username)).header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private static void expectViolation(ResultActions actions, String field, String code) throws Exception {
        actions.andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors[?(@.field == '" + field + "')].code").value(code));
    }

    private static org.springframework.test.web.servlet.request.RequestPostProcessor auth(String username) {
        return httpBasic(username, TestAccounts.PASSWORD);
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static String payload(String title, String description) {
        return "{\"title\": \"" + escape(title) + "\", \"description\": \"" + escape(description) + "\"}";
    }

    private static String escape(String value) {
        // \\u0000 в тестовых строках уже экранирован для JSON; прочие символы экранируются здесь.
        return value.replace("\"", "\\\"").replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t");
    }

    private static String taskId(MvcResult result) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(), "$.task.taskId");
    }

    private String businessKey(String taskId) {
        return jdbc.queryForObject("select business_key::text from task where task_id = ?::uuid", String.class,
                taskId);
    }
}
