package com.reliabletaskexchange.emulator.settings;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(SettingsController.class)
class SettingsWebTest {

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private EmulatorSettingRepository repository;

    @Test
    void exposesStoredSettingsWithUtcTimestamps() throws Exception {
        when(repository.findAllByOrderByKeyAsc()).thenReturn(List.of(
                new EmulatorSetting("instance.label", "test", "описание", Instant.parse("2026-01-02T03:04:05Z"))));
        mvc.perform(get("/api/settings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].key").value("instance.label"))
                .andExpect(jsonPath("$[0].updatedAt").value("2026-01-02T03:04:05Z"));
    }
}
