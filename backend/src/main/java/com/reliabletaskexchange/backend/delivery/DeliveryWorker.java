package com.reliabletaskexchange.backend.delivery;

import com.reliabletaskexchange.backend.delivery.DeliveryTransactions.Claim;
import com.reliabletaskexchange.backend.delivery.DeliveryTransactions.StaleLeaseException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Один тик worker: восстановить истёкшие lease, затем последовательно захватывать и отправлять готовые записи.
 * Каждая запись захватывается непосредственно перед отправкой, поэтому lease покрывает ровно один HTTP-вызов.
 * Метод не транзакционный: транзакции короткие и находятся в {@link DeliveryTransactions}.
 */
public class DeliveryWorker {

    private static final Logger log = LoggerFactory.getLogger(DeliveryWorker.class);

    public record TickResult(int recovered, int delivered, int stale, int failedCompletions) {
    }

    private final DeliveryTransactions transactions;
    private final ExternalTaskClient client;
    private final String workerId;
    private final int batchSize;
    private final AtomicBoolean stopping = new AtomicBoolean(false);

    public DeliveryWorker(DeliveryTransactions transactions, ExternalTaskClient client, String workerId, int batchSize) {
        this.transactions = transactions;
        this.client = client;
        this.workerId = workerId;
        this.batchSize = batchSize;
    }

    public String workerId() {
        return workerId;
    }

    /** Просит текущий тик завершиться после текущей записи. */
    public void stop() {
        stopping.set(true);
    }

    public TickResult tick() {
        int recovered = transactions.recoverExpiredLeases(batchSize);
        int delivered = 0;
        int stale = 0;
        int failed = 0;
        while (delivered + stale + failed < batchSize && !stopping.get()) {
            Optional<Claim> claimed = transactions.claimNext(workerId);
            if (claimed.isEmpty()) {
                break;
            }
            Claim claim = claimed.get();
            // HTTP — вне транзакции БД: lease защищает запись, пока идёт сетевой вызов.
            DeliveryResult result = client.deliver(claim.request());
            try {
                transactions.complete(claim, result);
                delivered++;
            } catch (StaleLeaseException ex) {
                stale++;
                log.warn("Stale delivery completion ignored taskId={} attemptId={} outcome={}", claim.taskId(),
                        claim.attemptId(), result.outcome());
            } catch (RuntimeException ex) {
                // Транзакция завершения откатилась; запись останется IN_PROGRESS до истечения lease и будет
                // восстановлена с исходом ABANDONED_UNKNOWN. Ложного ACKNOWLEDGED не возникает.
                failed++;
                log.error("Delivery completion failed taskId={} attemptId={} error={}", claim.taskId(),
                        claim.attemptId(), ex.getClass().getName());
            }
        }
        return new TickResult(recovered, delivered, stale, failed);
    }
}
