package com.reliabletaskexchange.emulator.settings;

import java.time.Instant;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Только чтение. Изменение конфигурации и fault modes — отдельная задача. */
@RestController
@RequestMapping("/api/settings")
public class SettingsController {

    public record SettingView(String key, String value, String description, Instant updatedAt) {
    }

    private final EmulatorSettingRepository repository;

    public SettingsController(EmulatorSettingRepository repository) {
        this.repository = repository;
    }

    @GetMapping
    public List<SettingView> list() {
        return repository.findAllByOrderByKeyAsc().stream()
                .map(s -> new SettingView(s.getKey(), s.getValue(), s.getDescription(), s.getUpdatedAt()))
                .toList();
    }
}
