package com.reliabletaskexchange.emulator.health;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.reliabletaskexchange.emulator.config.TimeConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(HealthController.class)
@Import(TimeConfig.class)
class HealthWebTest {

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private DatabaseProbe databaseProbe;

    @Test
    void reportsUpWhenDatabaseIsReachable() throws Exception {
        when(databaseProbe.check()).thenReturn(ComponentStatus.UP);
        mvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.service").value("emulator"))
                .andExpect(jsonPath("$.database").value("UP"));
    }

    @Test
    void reports503WhenDatabaseIsDown() throws Exception {
        when(databaseProbe.check()).thenReturn(ComponentStatus.DOWN);
        mvc.perform(get("/api/health"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("DOWN"));
    }
}
