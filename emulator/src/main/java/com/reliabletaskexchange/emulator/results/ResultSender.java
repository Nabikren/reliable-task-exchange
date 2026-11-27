package com.reliabletaskexchange.emulator.results;

import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Один тик отправителя: восстановить истёкшие lease, затем последовательно отправить готовые результаты. */
public class ResultSender {

    private static final Logger log = LoggerFactory.getLogger(ResultSender.class);

    public record TickResult(int recovered, int delivered, int failed, int stale) {
    }

    private final ResultDispatchTransactions transactions;
    private final ResultHttpClient client;
    private final int batchSize;

    public ResultSender(ResultDispatchTransactions transactions, ResultHttpClient client, int batchSize) {
        this.transactions = transactions;
        this.client = client;
        this.batchSize = batchSize;
    }

    public TickResult tick() {
        int recovered = transactions.recoverExpired(batchSize);
        int delivered = 0;
        int failed = 0;
        int stale = 0;
        while (delivered + failed + stale < batchSize && !Thread.currentThread().isInterrupted()) {
            Optional<ResultDispatchTransactions.Claim> claim = transactions.claimNext();
            if (claim.isEmpty()) {
                break;
            }
            ResultHttpClient.SendResult result = client.send(claim.get());
            if (!transactions.complete(claim.get(), result)) {
                stale++;
            } else if (result.delivered()) {
                delivered++;
            } else {
                failed++;
                log.info("Result send failed messageId={} attempt={} errorCode={}", claim.get().messageId(),
                        claim.get().attemptNumber(), result.errorCode());
            }
        }
        return new TickResult(recovered, delivered, failed, stale);
    }
}
