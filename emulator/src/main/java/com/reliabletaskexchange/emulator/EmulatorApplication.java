package com.reliabletaskexchange.emulator;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Эмулятор внешней системы. Отдельный процесс, отдельная PostgreSQL БД и собственная история Flyway.
 * Принимает задания по контракту v1, исполняет каждый businessKey не более одного раза, воспроизводит
 * управляемые сбои и формирует сохраняемые результаты.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class EmulatorApplication {

    public static void main(String[] args) {
        SpringApplication.run(EmulatorApplication.class, args);
    }
}
