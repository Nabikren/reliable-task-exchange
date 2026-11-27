package com.reliabletaskexchange.backend.reconciliation;

import java.util.UUID;

/**
 * Точка наблюдения внутри транзакции локального снимка сверки: вызывается после первого SELECT (задание) и до
 * остальных. В приложении — no-op; интеграционный тест использует её как барьер, чтобы детерминированно
 * зафиксировать конкурентное изменение между чтениями и доказать согласованность снимка.
 */
@FunctionalInterface
public interface LocalSnapshotProbe {

    LocalSnapshotProbe NONE = taskId -> { };

    void afterFirstRead(UUID taskId);
}
