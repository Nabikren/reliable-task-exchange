package com.reliabletaskexchange.emulator;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Эмулятор внешней системы. Отдельный процесс, отдельная PostgreSQL БД и собственная история Flyway.
 * Режимы сбоев и бизнес-исполнение добавляются отдельной задачей поверх {@code emulator_setting}.
 */
@SpringBootApplication
public class EmulatorApplication {

    public static void main(String[] args) {
        SpringApplication.run(EmulatorApplication.class, args);
    }
}
