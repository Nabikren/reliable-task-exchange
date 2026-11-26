package com.reliabletaskexchange.backend.security;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.reliabletaskexchange.backend.config.TimeConfig;
import com.reliabletaskexchange.backend.health.ComponentStatus;
import com.reliabletaskexchange.backend.health.DatabaseProbe;
import com.reliabletaskexchange.backend.health.HealthController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Серверная проверка разграничения ролей на реальной цепочке Spring Security (без БД):
 * аутентификация HTTP Basic + авторизация по URL.
 */
@WebMvcTest(controllers = {AccessProbeController.class, HealthController.class})
@Import({SecurityConfig.class, TimeConfig.class, AccessControlWebTest.TestUsers.class})
class AccessControlWebTest {

    @TestConfiguration(proxyBeanMethods = false)
    static class TestUsers {
        @Bean
        UserDetailsService testUsers() {
            return new InMemoryUserDetailsManager(
                    User.withUsername("ivan").password("{noop}pw-initiator").roles("INITIATOR").build(),
                    User.withUsername("olga").password("{noop}pw-operator").roles("OPERATOR").build());
        }
    }

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private DatabaseProbe databaseProbe;

    @Test
    void healthIsPublicAndReportsDatabaseUp() throws Exception {
        when(databaseProbe.check()).thenReturn(ComponentStatus.UP);
        mvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.service").value("backend"))
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.database").value("UP"))
                .andExpect(jsonPath("$.checkedAt").exists());
    }

    @Test
    void healthReturns503WhenDatabaseIsDown() throws Exception {
        when(databaseProbe.check()).thenReturn(ComponentStatus.DOWN);
        mvc.perform(get("/api/health"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("DOWN"));
    }

    @Test
    void anonymousIsRejectedFromProtectedEndpoints() throws Exception {
        mvc.perform(get("/api/me")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/initiator/access-probe")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/operator/access-probe")).andExpect(status().isUnauthorized());
    }

    @Test
    void wrongPasswordIsRejected() throws Exception {
        mvc.perform(get("/api/me").with(httpBasic("ivan", "wrong"))).andExpect(status().isUnauthorized());
    }

    @Test
    void initiatorReachesOnlyInitiatorArea() throws Exception {
        mvc.perform(get("/api/initiator/access-probe").with(httpBasic("ivan", "pw-initiator")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.area").value("INITIATOR"))
                .andExpect(jsonPath("$.username").value("ivan"));
        mvc.perform(get("/api/operator/access-probe").with(httpBasic("ivan", "pw-initiator")))
                .andExpect(status().isForbidden());
    }

    @Test
    void operatorReachesOnlyOperatorArea() throws Exception {
        mvc.perform(get("/api/operator/access-probe").with(httpBasic("olga", "pw-operator")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.area").value("OPERATOR"));
        mvc.perform(get("/api/initiator/access-probe").with(httpBasic("olga", "pw-operator")))
                .andExpect(status().isForbidden());
    }

    @Test
    void meReturnsInternalRoleCode() throws Exception {
        mvc.perform(get("/api/me").with(httpBasic("olga", "pw-operator")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("olga"))
                .andExpect(jsonPath("$.roles.length()").value(1))
                .andExpect(jsonPath("$.roles[0]").value("OPERATOR"));
    }
}
