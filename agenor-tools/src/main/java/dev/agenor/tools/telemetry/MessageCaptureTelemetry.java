package dev.agenor.tools.telemetry;

import dev.agenor.core.Message;
import dev.agenor.core.dialogue.DialogueMessage;
import dev.agenor.core.messaging.Subscription;
import dev.agenor.core.telemetry.AgenorTelemetry;
import dev.agenor.core.telemetry.Span;
import dev.agenor.core.telemetry.SpanBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * A telemetry that also tells the console's capture which messages reached this node, on a
 * transport the capture cannot subscribe to.
 *
 * <p>{@code MessageSnifferAgent} and {@code ScenarioRunner} capture through
 * {@code FilterableSubscriber}, which only the in-memory dispatcher implements: on Redis they
 * saw nothing. What Redis does have is two receive spans carrying a message's addressing:
 * {@code message.receive}, emitted by the adapter's consumer loop for every entry it reads from
 * a topic stream or the node's stream, and {@code agent.receive}, emitted by an agent's mailbox
 * for each message addressed to that agent. A topic message reaches an
 * {@code @AgenorMessageHandler} without passing through the mailbox, so only the first covers
 * it, and the first is configured on the Redis factory rather than on the runtime. Give this
 * telemetry to both, and the sniffer and {@code ScenarioRunner} fall back to it:
 * <pre>{@code
 * var telemetry = new MessageCaptureTelemetry(otelOrNoop);
 * var factory = RedisMessagingFactory.builder().uri(uri).nodeId("node-1")
 *         .telemetry(telemetry)
 *         .build();
 * var runtime = AgenorRuntime.builder()
 *         .messageDispatcher(factory.messageDispatcher(() -> directory))
 *         .telemetry(telemetry)
 *         .build();
 * SnifferSupport.register(runtime, console.getMessageHistory());
 * }</pre>
 *
 * <p>Given to the runtime only, it captures what is addressed to an agent, and misses topic
 * messages.
 *
 * <p>Every span still goes to the delegate, so tracing is unchanged. What is captured is less
 * than the sniffer sees in memory:
 * <ul>
 *   <li><b>No payload.</b> A span carries the message's addressing, not its content, so a
 *       captured message has {@code content() == null}, and a filter or assertion on content
 *       finds nothing.</li>
 *   <li><b>This node only.</b> A message sent by a local agent to an agent on another node is
 *       captured by that node, if it runs one of these.</li>
 *   <li><b>Once per message.</b> A message seen by both spans, read by several topic
 *       subscriptions on this node, or redelivered after a restart, is captured the first time;
 *       the receiver is the message's own {@code receiverId}, so {@code null} for a topic
 *       message.</li>
 *   <li><b>At receipt.</b> The timestamp is when this node started handling the message, not
 *       when it was sent.</li>
 * </ul>
 *
 * @since 0.43.0
 */
public final class MessageCaptureTelemetry implements AgenorTelemetry, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MessageCaptureTelemetry.class);

    /** The two spans read: the Redis consumer loop's, and the mailbox's. */
    private static final Set<String> RECEIVE_SPANS = Set.of("message.receive", "agent.receive");

    /** How many message ids are remembered to capture each message once. */
    private static final int SEEN_CAPACITY = 10_000;

    private final AgenorTelemetry delegate;
    private final CopyOnWriteArrayList<Consumer<Message>> listeners = new CopyOnWriteArrayList<>();
    private final Map<String, Boolean> seen = new LinkedHashMap<>(256, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > SEEN_CAPACITY;
        }
    };

    /** Captures without tracing: every span goes to {@link AgenorTelemetry#noop()}. */
    public MessageCaptureTelemetry() {
        this(AgenorTelemetry.noop());
    }

    /**
     * Captures and passes every span on to {@code delegate}.
     *
     * @param delegate the telemetry that traces, such as an {@code OtelAgenorTelemetry}; never
     *                 {@code null}
     */
    public MessageCaptureTelemetry(AgenorTelemetry delegate) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
    }

    /**
     * Calls {@code listener} with each message this node receives from now on, once per
     * message id, on the thread that is about to handle it. A listener that throws is logged and
     * does not stop the message.
     *
     * @param listener receives the captured message; never {@code null}
     * @return the subscription that stops the calls
     */
    public Subscription subscribe(Consumer<Message> listener) {
        Objects.requireNonNull(listener, "listener");
        listeners.add(listener);
        return Subscription.of("capture-" + UUID.randomUUID(), () -> listeners.remove(listener));
    }

    @Override
    public SpanBuilder spanBuilder(String operationName) {
        SpanBuilder builder = delegate.spanBuilder(operationName);
        if (!RECEIVE_SPANS.contains(operationName) || listeners.isEmpty()) {
            return builder;
        }
        return new CapturingSpanBuilder(builder);
    }

    /** Closes the delegate when it is closeable, as the runtime would have on stop. */
    @Override
    public void close() throws Exception {
        if (delegate instanceof AutoCloseable closeable) {
            closeable.close();
        }
    }

    private void capture(Map<String, String> attributes) {
        String id = attributes.get("message.id");
        if (id == null || id.isEmpty() || !firstTime(id)) {
            return;
        }
        Map<String, String> headers = new HashMap<>();
        String conversationId = blankToNull(attributes.get("conversation.id"));
        if (conversationId != null) {
            headers.put(DialogueMessage.CONVERSATION_ID_HEADER, conversationId);
        }
        Message message = new Message(
                id,
                blankToNull(attributes.get("message.topic")),
                blankToNull(attributes.get("agent.sender")),
                blankToNull(attributes.get("message.receiver")),
                blankToNull(attributes.get("message.correlation_id")),
                null,
                headers,
                Instant.now());
        for (Consumer<Message> listener : listeners) {
            try {
                listener.accept(message);
            } catch (RuntimeException e) {
                log.warn("Message capture listener failed on {}: {}", id, e.getMessage());
            }
        }
    }

    private boolean firstTime(String id) {
        synchronized (seen) {
            return seen.put(id, Boolean.TRUE) == null;
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    /** Forwards everything to the delegate's builder and keeps the string attributes. */
    private final class CapturingSpanBuilder implements SpanBuilder {

        private final SpanBuilder builder;
        private final Map<String, String> attributes = new HashMap<>();

        private CapturingSpanBuilder(SpanBuilder builder) {
            this.builder = builder;
        }

        @Override
        public SpanBuilder setAttribute(String key, String value) {
            attributes.put(key, value);
            builder.setAttribute(key, value);
            return this;
        }

        @Override
        public SpanBuilder setAttribute(String key, long value) {
            builder.setAttribute(key, value);
            return this;
        }

        @Override
        public SpanBuilder setAttribute(String key, boolean value) {
            builder.setAttribute(key, value);
            return this;
        }

        @Override
        public Span startSpan() {
            capture(attributes);
            return builder.startSpan();
        }
    }
}
