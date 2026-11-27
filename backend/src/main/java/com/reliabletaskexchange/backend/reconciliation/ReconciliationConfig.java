package com.reliabletaskexchange.backend.reconciliation;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class ReconciliationConfig {

    @Bean
    EmulatorDiagnosticsClient emulatorDiagnosticsClient(ReconciliationProperties properties) {
        return new EmulatorDiagnosticsClient(properties);
    }
}
