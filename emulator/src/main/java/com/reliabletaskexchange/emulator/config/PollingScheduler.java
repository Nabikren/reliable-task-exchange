package com.reliabletaskexchange.emulator.config;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Один фоновый поток с фиксированной паузой между тиками. Останавливается вместе с приложением: новые тики не
 * стартуют, текущий получает {@code stopTimeout} на завершение, затем прерывается.
 */
public class PollingScheduler implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(PollingScheduler.class);

    private final String name;
    private final Runnable tick;
    private final Duration interval;
    private final Duration stopTimeout;
    private ScheduledExecutorService executor;
    private volatile boolean running;

    public PollingScheduler(String name, Runnable tick, Duration interval, Duration stopTimeout) {
        this.name = name;
        this.tick = tick;
        this.interval = interval;
        this.stopTimeout = stopTimeout;
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, name));
        executor.scheduleWithFixedDelay(() -> {
            try {
                tick.run();
            } catch (RuntimeException ex) {
                log.error("{} tick failed: {}", name, ex.getClass().getName());
            }
        }, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
        running = true;
        log.info("{} started interval={}", name, interval);
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(stopTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException ex) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
        running = false;
        log.info("{} stopped", name);
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
