package com.reliabletaskexchange.backend;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.reliabletaskexchange.backend.support.PostgresTestcontainersConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

/** Безопасное значение по умолчанию: без явного флага seed-учётки не принимаются. */
@SpringBootTest(properties = "rte.security.demo-users.enabled=false")
@AutoConfigureMockMvc
@Import(PostgresTestcontainersConfiguration.class)
class DemoUsersDisabledIT {

    @Autowired
    private MockMvc mvc;

    @Test
    void seededCredentialsAreRejectedByDefault() throws Exception {
        mvc.perform(get("/api/operator/access-probe").with(httpBasic("operator", "operator-demo")))
                .andExpect(status().isUnauthorized());
    }
}
