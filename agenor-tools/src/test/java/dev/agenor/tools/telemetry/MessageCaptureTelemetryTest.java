package dev.agenor.tools.telemetry;

import dev.agenor.core.Message;
import dev.agenor.core.dialogue.DialogueMessage;
import dev.agenor.core.mailbox.MailboxConfig;
import dev.agenor.core.dialogue.Performative;
import dev.agenor.core.messaging.Subscription;
import dev.agenor.core.telemetry.AgenorTelemetry;
import dev.agenor.core.telemetry.Span;
import dev.agenor.core.telemetry.SpanBuilder;
import dev.agenor.core.telemetry.SpanScope;
import dev.agenor.core.telemetry.SpanStatus;
import dev.agenor.runtime.mailbox.DefaultAgentMailbox;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The capture reads the mailbox's {@code agent.receive} span, so it is driven here through a
 * real {@link DefaultAgentMailbox} rather than by calling the span builder by hand: a renamed
 * attribute on the mailbox side would turn this red.
 *
 * <p>That it works over Redis, where the sniffer had nothing else, is
 * {@code ConsoleCaptureRedisIT} in {@code agenor-examples}.
 */
@DisplayName("MessageCaptureTelemetry")
class MessageCaptureTelemetryTest {

    private DefaultAgentMailbox mailbox;

    @AfterEach
    void tearDown() {
        if (mailbox != null) {
            mailbox.stop();
        }
    }

    private void startMailbox(AgenorTelemetry telemetry) {
        mailbox = new DefaultAgentMailbox("agent-a", MailboxConfig.defaults(),
                m -> CompletableFuture.completedFuture(null), telemetry);
        mailbox.start();
    }

    @Test
    @Timeout(5)
    @DisplayName("a received message is captured with its addressing and without its payload")
    void capturesAddressingWithoutPayload() throws Exception {
        var capture = new MessageCaptureTelemetry();
        BlockingQueue<Message> captured = new LinkedBlockingQueue<>();
        capture.subscribe(captured::add);
        startMailbox(capture);

        mailbox.offer(Message.builder()
                .id("m-1").topic("orders.new").senderId("peer").receiverId("agent-a")
                .correlationId("corr-1").content("secret").build()).join();

        Message message = captured.poll(2, TimeUnit.SECONDS);
        assertThat(message).isNotNull();
        assertThat(message.id()).isEqualTo("m-1");
        assertThat(message.topic()).isEqualTo("orders.new");
        assertThat(message.senderId()).isEqualTo("peer");
        assertThat(message.receiverId()).isEqualTo("agent-a");
        assertThat(message.correlationId()).isEqualTo("corr-1");
        assertThat(message.content()).isNull();
        assertThat(message.headers()).isEmpty();
    }

    @Test
    @Timeout(5)
    @DisplayName("a dialogue message keeps its conversation id, so the console can group it")
    void keepsTheConversationId() throws Exception {
        var capture = new MessageCaptureTelemetry();
        BlockingQueue<Message> captured = new LinkedBlockingQueue<>();
        capture.subscribe(captured::add);
        startMailbox(capture);

        mailbox.offer(DialogueMessage.builder()
                .conversationId("conv-7").senderId("peer").receiverId("agent-a")
                .performative(Performative.REQUEST).content("do it")
                .build().toMessage()).join();

        Message message = captured.poll(2, TimeUnit.SECONDS);
        assertThat(message).isNotNull();
        assertThat(message.headers())
                .containsEntry(DialogueMessage.CONVERSATION_ID_HEADER, "conv-7");
    }

    @Test
    @Timeout(5)
    @DisplayName("a message received twice is captured once, and a topic message has no receiver")
    void capturesEachMessageOnce() throws Exception {
        var capture = new MessageCaptureTelemetry();
        BlockingQueue<Message> captured = new LinkedBlockingQueue<>();
        capture.subscribe(captured::add);
        startMailbox(capture);

        var broadcast = Message.builder().id("b-1").topic("news").senderId("peer")
                .content("x").build();
        mailbox.offer(broadcast).join();
        mailbox.offer(broadcast).join();

        Message message = captured.poll(2, TimeUnit.SECONDS);
        assertThat(message).isNotNull();
        assertThat(message.receiverId()).isNull();
        assertThat(captured.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    @DisplayName("the Redis consumer loop's message.receive is read too, and the mailbox's span after it adds nothing")
    void readsTheTransportReceiveSpan() throws Exception {
        // Mirrors ConsumerLoop's attributes: a topic message reaches an @AgenorMessageHandler
        // without a mailbox, so on Redis this span is the only one that sees it
        var capture = new MessageCaptureTelemetry();
        BlockingQueue<Message> captured = new LinkedBlockingQueue<>();
        capture.subscribe(captured::add);
        startMailbox(capture);

        capture.spanBuilder("message.receive")
                .setAttribute("message.id", "r-1")
                .setAttribute("message.topic", "orders.new")
                .setAttribute("agent.sender", "peer")
                .setAttribute("message.receiver", "agent-a")
                .setAttribute("message.correlation_id", "")
                .setAttribute("conversation.id", "")
                .setAttribute("transport.type", "redis")
                .startSpan().end();
        mailbox.offer(Message.builder().id("r-1").topic("orders.new").senderId("peer")
                .receiverId("agent-a").content("x").build()).join();

        Message message = captured.poll(2, TimeUnit.SECONDS);
        assertThat(message).isNotNull();
        assertThat(message.receiverId()).isEqualTo("agent-a");
        assertThat(message.correlationId()).isNull();
        assertThat(captured.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    @DisplayName("a span the capture does not read goes to the delegate untouched")
    void otherSpansAreNotCaptured() {
        var capture = new MessageCaptureTelemetry();
        BlockingQueue<Message> captured = new LinkedBlockingQueue<>();
        capture.subscribe(captured::add);

        capture.spanBuilder("message.send").setAttribute("message.id", "s-1").startSpan().end();

        assertThat(captured).isEmpty();
    }

    @Test
    @Timeout(5)
    @DisplayName("every span still reaches the delegate, attributes included")
    void delegatesEverySpan() throws Exception {
        var delegate = new RecordingTelemetry();
        var capture = new MessageCaptureTelemetry(delegate);
        BlockingQueue<Message> captured = new LinkedBlockingQueue<>();
        capture.subscribe(captured::add);
        startMailbox(capture);

        capture.spanBuilder("llm.chat").setAttribute("llm.model", "qwen").startSpan().end();
        mailbox.offer(Message.builder().id("m-2").senderId("peer").receiverId("agent-a")
                .content("x").build()).join();

        assertThat(captured.poll(2, TimeUnit.SECONDS)).isNotNull();
        awaitEnded(delegate, 2);
        assertThat(delegate.names).containsExactly("llm.chat", "agent.receive");
        assertThat(delegate.attributes.get("agent.receive"))
                .containsEntry("message.id", "m-2")
                .containsEntry("mailbox.lane", "push");
        assertThat(delegate.attributes.get("llm.chat")).containsEntry("llm.model", "qwen");
    }

    @Test
    @Timeout(5)
    @DisplayName("a listener that throws does not stop the message, nor the other listeners")
    void aFailingListenerIsContained() throws Exception {
        var capture = new MessageCaptureTelemetry();
        BlockingQueue<Message> captured = new LinkedBlockingQueue<>();
        BlockingQueue<Message> handled = new LinkedBlockingQueue<>();
        capture.subscribe(m -> { throw new IllegalStateException("boom"); });
        capture.subscribe(captured::add);
        mailbox = new DefaultAgentMailbox("agent-a", MailboxConfig.defaults(),
                m -> { handled.add(m); return CompletableFuture.completedFuture(null); }, capture);
        mailbox.start();

        mailbox.offer(Message.builder().id("m-3").senderId("peer").receiverId("agent-a")
                .content("x").build()).join();

        assertThat(captured.poll(2, TimeUnit.SECONDS)).isNotNull();
        assertThat(handled.poll(2, TimeUnit.SECONDS)).isNotNull();
    }

    @Test
    @Timeout(5)
    @DisplayName("after unsubscribe nothing more is captured")
    void unsubscribeStopsTheCalls() throws Exception {
        var capture = new MessageCaptureTelemetry();
        BlockingQueue<Message> captured = new LinkedBlockingQueue<>();
        Subscription subscription = capture.subscribe(captured::add);
        startMailbox(capture);

        subscription.unsubscribe();
        mailbox.offer(Message.builder().id("m-4").senderId("peer").receiverId("agent-a")
                .content("x").build()).join();

        assertThat(captured.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    @DisplayName("close() closes a closeable delegate, so the runtime's flush on stop still happens")
    void closeReachesTheDelegate() throws Exception {
        var closed = new AtomicBoolean();
        class ClosingTelemetry extends RecordingTelemetry implements AutoCloseable {
            @Override
            public void close() {
                closed.set(true);
            }
        }
        new MessageCaptureTelemetry(new ClosingTelemetry()).close();

        assertThat(closed).isTrue();
    }

    private static void awaitEnded(RecordingTelemetry telemetry, int count) throws InterruptedException {
        var until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (telemetry.ended.size() < count && System.nanoTime() < until) {
            Thread.sleep(10);
        }
    }

    static class RecordingTelemetry implements AgenorTelemetry {

        final List<String> names = new CopyOnWriteArrayList<>();
        final List<String> ended = new CopyOnWriteArrayList<>();
        final Map<String, Map<String, String>> attributes = new ConcurrentHashMap<>();

        @Override
        public SpanBuilder spanBuilder(String operationName) {
            names.add(operationName);
            var attrs = new ConcurrentHashMap<String, String>();
            attributes.put(operationName, attrs);
            return new SpanBuilder() {
                @Override
                public SpanBuilder setAttribute(String key, String value) {
                    attrs.put(key, value);
                    return this;
                }

                @Override
                public SpanBuilder setAttribute(String key, long value) {
                    return this;
                }

                @Override
                public SpanBuilder setAttribute(String key, boolean value) {
                    return this;
                }

                @Override
                public Span startSpan() {
                    return new Span() {
                        @Override public Span setAttribute(String key, String value) { return this; }
                        @Override public Span setAttribute(String key, long value) { return this; }
                        @Override public Span setAttribute(String key, boolean value) { return this; }
                        @Override public Span setAttribute(String key, double value) { return this; }
                        @Override public Span recordException(Throwable t) { return this; }
                        @Override public Span setStatus(SpanStatus status) { return this; }
                        @Override public SpanScope makeCurrent() { return () -> { }; }
                        @Override public void end() { ended.add(operationName); }
                    };
                }
            };
        }
    }
}
