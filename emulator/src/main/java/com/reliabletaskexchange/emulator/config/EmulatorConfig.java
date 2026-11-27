package com.reliabletaskexchange.emulator.config;

import com.reliabletaskexchange.emulator.execution.ExecutionService;
import com.reliabletaskexchange.emulator.execution.InstanceId;
import com.reliabletaskexchange.emulator.results.ResultDispatchTransactions;
import com.reliabletaskexchange.emulator.results.ResultHttpClient;
import com.reliabletaskexchange.emulator.results.ResultSender;
import java.net.InetAddress;
import java.time.Duration;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class EmulatorConfig {

    private static final Logger log = LoggerFactory.getLogger(EmulatorConfig.class);

    @Bean
    InstanceId instanceId(EmulatorProperties properties) {
        if (!properties.instanceId().isEmpty()) {
            return new InstanceId(properties.instanceId());
        }
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception ex) {
            host = "emulator";
        }
        return new InstanceId((host.length() > 80 ? host.substring(0, 80) : host) + "-"
                + UUID.randomUUID().toString().substring(0, 8));
    }

    @Bean
    ResultHttpClient resultHttpClient(EmulatorProperties properties) {
        return new ResultHttpClient(properties.results());
    }

    @Bean
    ResultSender resultSender(ResultDispatchTransactions transactions, ResultHttpClient client,
            EmulatorProperties properties) {
        if (!properties.results().enabled()) {
            log.info("Result sender is disabled (rte.emulator.results.enabled=false); result rows stay in the outbox");
        }
        return new ResultSender(transactions, client, properties.results().batchSize());
    }

    /** Фоновое исполнение принятых операций (по умолчанию включено). */
    @Bean
    @ConditionalOnBooleanProperty(name = "rte.emulator.execution.enabled", matchIfMissing = true)
    PollingScheduler executionScheduler(ExecutionService execution, EmulatorProperties properties) {
        int batch = properties.execution().batchSize();
        return new PollingScheduler("rte-emulator-execution", () -> {
            for (int i = 0; i < batch && execution.executeNext().isPresent(); i++) {
                // исполняем до batch операций за тик
            }
        }, properties.execution().pollInterval(), Duration.ofSeconds(5));
    }

    /** Отправка результатов (callback C05) — только при явном включении. */
    @Bean
    @ConditionalOnBooleanProperty(name = "rte.emulator.results.enabled")
    PollingScheduler resultScheduler(ResultSender sender, EmulatorProperties properties) {
        return new PollingScheduler("rte-emulator-results", sender::tick, properties.results().pollInterval(),
                properties.results().exchangeDeadline().plusSeconds(5));
    }
}
