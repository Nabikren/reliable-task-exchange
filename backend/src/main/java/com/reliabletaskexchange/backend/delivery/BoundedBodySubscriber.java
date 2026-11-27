package com.reliabletaskexchange.backend.delivery;

import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Подписчик тела ответа с жёстким пределом памяти: копирует не более {@code limit + 1} байт и, как только
 * предел превышен, отменяет подписку (JDK закрывает соединение) и завершается этими {@code limit + 1} байтами.
 * Вызывающий код по длине {@code > limit} узнаёт, что тело слишком большое.
 *
 * <p>Сам подписчик не ограничивает время: общий deadline обеспечивает {@link ExternalTaskClient}, который при
 * его истечении вызывает {@link #cancel()} и отменяет future обмена.
 */
public final class BoundedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {

    private final int limit;
    private final byte[] buffer;
    private int size;
    private final CompletableFuture<byte[]> result = new CompletableFuture<>();
    private final AtomicReference<Flow.Subscription> subscription = new AtomicReference<>();

    public BoundedBodySubscriber(int limit) {
        this.limit = limit;
        this.buffer = new byte[limit + 1];
    }

    @Override
    public void onSubscribe(Flow.Subscription s) {
        if (!subscription.compareAndSet(null, s) || result.isDone()) {
            s.cancel();
            return;
        }
        s.request(1);
    }

    @Override
    public void onNext(List<ByteBuffer> items) {
        if (result.isDone()) {
            return;
        }
        for (ByteBuffer item : items) {
            int take = Math.min(item.remaining(), buffer.length - size);
            item.get(buffer, size, take);
            size += take;
            if (size > limit) {
                // Предел превышен: дальше не читаем, соединение закрывается отменой подписки.
                result.complete(Arrays.copyOf(buffer, size));
                cancel();
                return;
            }
        }
        Flow.Subscription s = subscription.get();
        if (s != null) {
            s.request(1);
        }
    }

    @Override
    public void onError(Throwable throwable) {
        result.completeExceptionally(throwable);
    }

    @Override
    public void onComplete() {
        result.complete(Arrays.copyOf(buffer, size));
    }

    @Override
    public CompletionStage<byte[]> getBody() {
        return result;
    }

    /** Прекращает чтение и освобождает соединение. Идемпотентно. */
    public void cancel() {
        Flow.Subscription s = subscription.getAndSet(CANCELLED);
        if (s != null && s != CANCELLED) {
            s.cancel();
        }
    }

    private static final Flow.Subscription CANCELLED = new Flow.Subscription() {
        @Override
        public void request(long n) {
        }

        @Override
        public void cancel() {
        }
    };
}
