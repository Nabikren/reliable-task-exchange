package com.reliabletaskexchange.backend.delivery;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Фоновый запуск worker одним потоком с фиксированной паузой между тиками. При остановке приложения
 * текущий тик завершает текущую запись (HTTP ограничен таймаутами), новые тики не запускаются.
 */
public class DeliveryScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(DeliveryScheduler.class);

    private final DeliveryWorker worker;
    private final DeliveryProperties properties;
    private ScheduledExecutorService executor;
    private volatile boolean running;

    public DeliveryScheduler(DeliveryWorker worker, DeliveryProperties properties) {
        this.worker = worker;
        this.properties = properties;
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "rte-delivery-worker");
            t.setDaemon(false);
            return t;
        });
        long interval = properties.pollInterval().toMillis();
        executor.scheduleWithFixedDelay(this::safeTick, interval, interval, TimeUnit.MILLISECONDS);
        running = true;
        log.info("Outbox delivery worker started workerId={} endpoint={} pollInterval={} batchSize={}",
                worker.workerId(), properties.externalTasksUri(), properties.pollInterval(), properties.batchSize());
    }

    private void safeTick() {
        try {
            worker.tick();
        } catch (RuntimeException ex) {
            log.error("Delivery tick failed: {}", ex.getClass().getName());
        }
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        worker.stop();
        executor.shutdown();
        long waitMillis = properties.connectTimeout().plus(properties.requestTimeout()).toMillis() + 5_000;
        try {
            if (!executor.awaitTermination(waitMillis, TimeUnit.MILLISECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException ex) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        running = false;
        log.info("Outbox delivery worker stopped workerId={}", worker.workerId());
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
