package com.reliabletaskexchange.backend.delivery;

import java.net.InetAddress;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class DeliveryConfig {

    private static final Logger log = LoggerFactory.getLogger(DeliveryConfig.class);

    @Bean
    DeliveryRandom deliveryRandom() {
        return () -> ThreadLocalRandom.current().nextDouble();
    }

    @Bean
    ExternalTaskClient externalTaskClient(DeliveryProperties properties) {
        return new ExternalTaskClient(properties);
    }

    @Bean
    DeliveryWorker deliveryWorker(DeliveryTransactions transactions, ExternalTaskClient client,
            DeliveryProperties properties) {
        String workerId = properties.workerId().isEmpty() ? defaultWorkerId() : properties.workerId();
        if (!properties.enabled()) {
            log.info("Outbox delivery worker is disabled (rte.delivery.enabled=false); no external calls are made");
        }
        return new DeliveryWorker(transactions, client, workerId, properties.batchSize());
    }

    @Bean
    @ConditionalOnBooleanProperty(name = "rte.delivery.enabled")
    DeliveryScheduler deliveryScheduler(DeliveryWorker worker, DeliveryProperties properties) {
        return new DeliveryScheduler(worker, properties);
    }

    private static String defaultWorkerId() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception ex) {
            host = "backend";
        }
        if (host.length() > 80) {
            host = host.substring(0, 80);
        }
        return host + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
