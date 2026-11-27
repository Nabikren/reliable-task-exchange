package com.reliabletaskexchange.backend.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.reliabletaskexchange.backend.delivery.DeliveryProperties;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * R02-P2-001: конфигурация не зависит от посторонних общих переменных окружения. Формат логов задаёт только
 * {@code RTE_LOG_FORMAT}; настройки worker имеют префикс {@code RTE_DELIVERY_} и безопасные умолчания.
 */
class NamespacedConfigurationTest {

    /** Переменная LOG_FORMAT без префикса RTE_ (в YAML, Compose, .env). */
    private static final Pattern BARE_LOG_FORMAT = Pattern.compile("(?<![A-Z0-9_])LOG_FORMAT");

    private static final Path ROOT = Path.of(System.getProperty("user.dir")).getParent();

    @Test
    void logFormatIsNamespacedEverywhere() throws IOException {
        for (String file : new String[] {"backend/src/main/resources/application.yml",
                "emulator/src/main/resources/application.yml", "docker-compose.yml", ".env.example"}) {
            String text = Files.readString(ROOT.resolve(file), StandardCharsets.UTF_8);
            assertThat(BARE_LOG_FORMAT.matcher(text).find()).as(file).isFalse();
            assertThat(text).as(file).contains("RTE_LOG_FORMAT");
        }
    }

    @Test
    void deliverySettingsAreNamespacedAndWorkerIsOffByDefault() throws IOException {
        String yaml = Files.readString(ROOT.resolve("backend/src/main/resources/application.yml"), StandardCharsets.UTF_8);
        assertThat(yaml).contains("enabled: ${RTE_DELIVERY_ENABLED:false}");
        String delivery = yaml.substring(yaml.indexOf("  delivery:"), yaml.indexOf("  # Inbox результатов"));
        Pattern placeholder = Pattern.compile("\\$\\{([A-Z0-9_]+):");
        var m = placeholder.matcher(delivery);
        int found = 0;
        while (m.find()) {
            assertThat(m.group(1)).startsWith("RTE_DELIVERY_");
            found++;
        }
        assertThat(found).isGreaterThanOrEqualTo(11);
        // C04: в обычном Compose worker включён (эмулятор реализует контракт), в самом приложении — выключен.
        String compose = Files.readString(ROOT.resolve("docker-compose.yml"), StandardCharsets.UTF_8);
        assertThat(compose).contains("RTE_DELIVERY_ENABLED: ${RTE_DELIVERY_ENABLED:-true}")
                // C05: эмулятор отправляет результаты в backend по имени сервиса.
                .contains("RTE_EMULATOR_RESULTS_ENABLED: ${RTE_EMULATOR_RESULTS_ENABLED:-true}")
                .contains("RTE_EMULATOR_RESULTS_CALLBACK_BASE_URL: ${RTE_EMULATOR_RESULTS_CALLBACK_BASE_URL:-http://backend:8080}");
    }

    @Test
    void deliveryPropertiesRejectUnsafeValues() {
        DeliveryProperties.Backoff backoff = new DeliveryProperties.Backoff(Duration.ofSeconds(1), Duration.ofMinutes(1), 0.5);
        assertThatThrownBy(() -> new DeliveryProperties(false, URI.create("http://u:p@host"), "", Duration.ofSeconds(1),
                10, Duration.ofSeconds(30), Duration.ofSeconds(2), Duration.ofSeconds(5), backoff))
                .hasMessageContaining("credentials");
        assertThatThrownBy(() -> new DeliveryProperties(false, URI.create("http://host"), "", Duration.ofSeconds(1),
                10, Duration.ofSeconds(5), Duration.ofSeconds(2), Duration.ofSeconds(5), backoff))
                .hasMessageContaining("lease-duration");
        assertThatThrownBy(() -> new DeliveryProperties(false, URI.create("ftp://host"), "", Duration.ofSeconds(1),
                10, Duration.ofSeconds(30), Duration.ofSeconds(2), Duration.ofSeconds(5), backoff))
                .hasMessageContaining("http(s)");
        DeliveryProperties ok = new DeliveryProperties(false, URI.create("http://emulator:8081/"), "  ",
                Duration.ofSeconds(1), 10, Duration.ofSeconds(30), Duration.ofSeconds(2), Duration.ofSeconds(5), backoff);
        assertThat(ok.externalTasksUri()).isEqualTo(URI.create("http://emulator:8081/api/external/tasks"));
        assertThat(ok.workerId()).isEmpty();
    }
}
