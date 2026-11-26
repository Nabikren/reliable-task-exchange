package com.reliabletaskexchange.emulator.health;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Минимальная проверка доступности собственной БД эмулятора. */
@Component
public class DatabaseProbe {

    private static final Logger log = LoggerFactory.getLogger(DatabaseProbe.class);

    private final JdbcTemplate jdbcTemplate;

    public DatabaseProbe(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public ComponentStatus check() {
        try {
            Integer one = jdbcTemplate.queryForObject("select 1", Integer.class);
            return Integer.valueOf(1).equals(one) ? ComponentStatus.UP : ComponentStatus.DOWN;
        } catch (DataAccessException ex) {
            log.warn("Database health probe failed: {}", ex.getMostSpecificCause().getMessage());
            return ComponentStatus.DOWN;
        }
    }
}
