package com.reliabletaskexchange.backend.task;

/**
 * Нормализованные поля создания задания: Unicode NFC, переводы строк приведены к LF, пробелы по краям
 * обрезаны. Создаётся только через {@link TaskInputValidator}.
 */
public record TaskInput(String title, String description) {
}
