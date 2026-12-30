package com.agent.platform.perfsse;

import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-memory {@link ChatModel} for SSE concurrency stress tests. Echoes the latest user message back
 * as {@code chunks} small streaming chunks; no network I/O. Tracks active subscriptions so tests
 * can assert upstream streams were released after client disconnect / cancellation.
 */
class FakeChatModel implements ChatModel {

    private final int chunks;
    private final long completionDelayMillis;
    private final AtomicInteger activeSubscriptions = new AtomicInteger(0);

    FakeChatModel(int chunks) {
        this(chunks, 0);
    }

    FakeChatModel(int chunks, long completionDelayMillis) {
        this.chunks = chunks;
        this.completionDelayMillis = completionDelayMillis;
    }

    int activeSubscriptions() {
        return activeSubscriptions.get();
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(lastUserText(prompt)))));
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        String text = lastUserText(prompt);
        List<ChatResponse> out = new ArrayList<>();
        for (int i = 0; i < chunks; i++) {
            out.add(new ChatResponse(List.of(new Generation(new AssistantMessage(text + "#" + i)))));
        }
        Flux<ChatResponse> stream = Flux.fromIterable(out);
        if (completionDelayMillis > 0) {
            // Hold the stream open after the chunks until the artificial delay elapses.
            stream = stream.concatWith(Mono.delay(Duration.ofMillis(completionDelayMillis))
                    .thenMany(Flux.empty()));
        }
        return stream
                .doOnSubscribe(s -> activeSubscriptions.incrementAndGet())
                .doFinally(sig -> activeSubscriptions.decrementAndGet());
    }

    private String lastUserText(Prompt prompt) {
        if (prompt == null) {
            return "";
        }
        Message msg = prompt.getLastUserOrToolResponseMessage();
        return msg == null || msg.getText() == null ? "" : msg.getText();
    }
}
