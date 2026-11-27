package com.reliabletaskexchange.backend.reconciliation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class ReconciliationConfig {

    @Bean
    @ConditionalOnMissingBean
    LocalSnapshotProbe localSnapshotProbe() {
        return LocalSnapshotProbe.NONE;
    }

    @Bean
    EmulatorDiagnosticsClient emulatorDiagnosticsClient(ReconciliationProperties properties) {
        return new EmulatorDiagnosticsClient(properties);
    }
}
