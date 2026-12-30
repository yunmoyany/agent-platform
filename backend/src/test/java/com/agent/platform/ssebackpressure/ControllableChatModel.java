package com.agent.platform.ssebackpressure;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-memory, fully controllable {@link ChatModel} for SSE backpressure / disconnect tests.
 *
 * <p>Unlike a production model it performs no network I/O; it emits a fixed number of small chunks
 * (or a single on-error). It tracks subscription / cancellation / disposal counters so tests can
 * deterministically assert that an SSE client disconnect actually disposes the upstream model stream.
 */
class ControllableChatModel implements ChatModel {

    private final List<ChatResponse> chunks;
    private final Throwable failure;

    private final AtomicInteger activeSubscriptions = new AtomicInteger(0);
    private final AtomicInteger cancelSignals = new AtomicInteger(0);
    private final AtomicInteger disposeSignals = new AtomicInteger(0);
    private final CountDownLatch firstChunkLatch = new CountDownLatch(1);

    ControllableChatModel(int chunks, Throwable failure) {
        this.failure = failure;
        this.chunks = new ArrayList<>();
        for (int i = 0; i < chunks; i++) {
            this.chunks.add(new ChatResponse(List.of(
                    new Generation(new AssistantMessage("token#" + i)))));
        }
    }

    int activeSubscriptions() {
        return activeSubscriptions.get();
    }

    int cancelSignals() {
        return cancelSignals.get();
    }

    int disposeSignals() {
        return disposeSignals.get();
    }

    boolean awaitFirstChunk(long timeoutMillis) throws InterruptedException {
        return firstChunkLatch.await(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        String text = lastUserText(prompt);
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        if (failure != null) {
            return Flux.<ChatResponse>error(failure)
                    .doOnSubscribe(s -> activeSubscriptions.incrementAndGet())
                    .doFinally(sig -> activeSubscriptions.decrementAndGet());
        }
        return Flux.fromIterable(chunks)
                .doOnSubscribe(s -> activeSubscriptions.incrementAndGet())
                .doOnNext(ignored -> firstChunkLatch.countDown())
                .doOnCancel(() -> cancelSignals.incrementAndGet())
                .doFinally(sig -> {
                    activeSubscriptions.decrementAndGet();
                    disposeSignals.incrementAndGet();
                });
    }

    private String lastUserText(Prompt prompt) {
        if (prompt == null) {
            return "";
        }
        Message msg = prompt.getLastUserOrToolResponseMessage();
        return msg == null || msg.getText() == null ? "" : msg.getText();
    }
}
