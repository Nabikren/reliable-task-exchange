package com.reliabletaskexchange.emulator.settings;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface EmulatorSettingRepository extends JpaRepository<EmulatorSetting, String> {

    List<EmulatorSetting> findAllByOrderByKeyAsc();
}
