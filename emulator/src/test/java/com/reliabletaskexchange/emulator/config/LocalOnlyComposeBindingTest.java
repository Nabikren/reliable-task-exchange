package com.reliabletaskexchange.emulator.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * G02-P2-003: control/diagnostics API эмулятора не аутентифицирован и доступен также через frontend-proxy, поэтому
 * все опубликованные host-порты локального Compose по умолчанию привязаны к loopback через общий
 * {@code RTE_HOST_BIND_ADDRESS}. Фактический {@code HostIp} после интерполяции проверяют verify-скрипты
 * ({@code docker compose config --format json}).
 */
class LocalOnlyComposeBindingTest {

    private static final Path ROOT = Path.of(System.getProperty("user.dir")).getParent();
    private static final Pattern PORT_LINE = Pattern.compile("(?m)^\\s+-\\s+\"([^\"]+)\"\\s*$");
    private static final String BIND = "${RTE_HOST_BIND_ADDRESS:-127.0.0.1}:";

    @Test
    void everyPublishedPortDefaultsToLoopback() throws IOException {
        String compose = Files.readString(ROOT.resolve("docker-compose.yml"), StandardCharsets.UTF_8);
        String[] blocks = compose.split("(?m)^\\s+ports:\\s*$");
        assertThat(blocks).as("ports sections: frontend, backend, emulator").hasSize(4);
        List<String> bindings = new java.util.ArrayList<>();
        for (int i = 1; i < blocks.length; i++) {
            Matcher m = PORT_LINE.matcher(blocks[i].split("(?m)^\\s+[a-z_]+:\\s*$", 2)[0]);
            while (m.find()) {
                bindings.add(m.group(1));
            }
        }
        assertThat(bindings).containsExactlyInAnyOrder(
                BIND + "${BACKEND_PORT:-8080}:8080",
                BIND + "${EMULATOR_PORT:-8081}:8081",
                BIND + "${FRONTEND_PORT:-3000}:80");
    }

    @Test
    void envExampleKeepsLoopbackAndWarnsAboutLanOverride() throws IOException {
        String env = Files.readString(ROOT.resolve(".env.example"), StandardCharsets.UTF_8);
        assertThat(env).contains("RTE_HOST_BIND_ADDRESS=127.0.0.1").contains("0.0.0.0").contains("НЕ аутентифицированы");
    }
}
