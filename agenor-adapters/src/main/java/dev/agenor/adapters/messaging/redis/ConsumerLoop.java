package dev.agenor.adapters.messaging.redis;

import dev.agenor.core.MessageHandler;
import dev.agenor.core.deadletter.DeadLetter;
import dev.agenor.core.dialogue.DialogueMessage;
import dev.agenor.core.telemetry.AgenorTelemetry;
import dev.agenor.core.telemetry.SpanStatus;
import io.lettuce.core.Consumer;
import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.StreamMessage;
import io.lettuce.core.XAutoClaimArgs;
import io.lettuce.core.XReadArgs;
import io.lettuce.core.api.StatefulRedisConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manages a virtual-thread-based {@code XREADGROUP BLOCK} loop for a single stream.
 *
 * <p>On handler success the stream entry is acknowledged ({@code XACK}). On handler
 * failure the entry stays in the PEL for redelivery. After {@code maxDeliveryAttempts}
 * failures the entry is moved to the dead-letter stream and acknowledged.
 *
 * <p>Each successfully decoded message dispatch emits a {@code message.receive} span
 * via the injected {@link AgenorTelemetry}. The span carries:
 * <ul>
 *   <li>{@code message.id} — message identifier</li>
 *   <li>{@code message.topic} — topic, or empty string for point-to-point messages</li>
 *   <li>{@code agent.sender} — sender agent ID</li>
 *   <li>{@code message.correlation_id} — correlation ID (links receive span to publish span)</li>
 *   <li>{@code transport.type} — always {@code "redis"}</li>
 * </ul>
 * The span status is {@code OK} on handler success and {@code ERROR} when the handler
 * throws; the span is always ended, even when the entry is sent to the DLQ.
 */
final class ConsumerLoop {

    private static final Logger log = LoggerFactory.getLogger(ConsumerLoop.class);

    private final String streamKey;
    private final String consumerGroup;
    private final Consumer<String> consumer;
    private final MessageHandler handler;
    private final Runnable recreateGroup;
    private final RedisStreamClient client;
    private final RedisMessagingConfig config;
    private final AgenorTelemetry telemetry;
    private final RedisDeadLetterQueue deadLetters;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Thread loopThread;

    // Local delivery-attempt tracking (stream entry ID → attempt count).
    // A process restart resets this map; in that case Redis PEL retains the pending entries
    // and they are redelivered naturally.
    private final Map<String, AtomicInteger> deliveryAttempts = new ConcurrentHashMap<>();

    // Why the most recent attempt failed, per entry. Read once when the entry is exhausted:
    // without it a dead letter can only say that delivery failed, not what failed.
    private final Map<String, String> lastFailure = new ConcurrentHashMap<>();

    // Entries whose handler succeeded but whose XACK did not reach the broker. Such an entry is
    // still pending and comes back after pendingEntriesTimeoutMs; it is then acknowledged again
    // instead of being handled again. Like deliveryAttempts it does not survive a restart, and
    // like it, it holds an entry only until the broker has acknowledged it.
    private final Set<String> handledNotAcked = ConcurrentHashMap.newKeySet();

    ConsumerLoop(String streamKey, String consumerGroup, String consumerName,
                 MessageHandler handler, Runnable recreateGroup,
                 RedisStreamClient client, RedisMessagingConfig config) {
        this(streamKey, consumerGroup, consumerName, handler, recreateGroup, client, config,
                AgenorTelemetry.noop());
    }

    ConsumerLoop(String streamKey, String consumerGroup, String consumerName,
                 MessageHandler handler, Runnable recreateGroup,
                 RedisStreamClient client, RedisMessagingConfig config,
                 AgenorTelemetry telemetry) {
        this(streamKey, consumerGroup, consumerName, handler, recreateGroup, client, config, telemetry,
                new RedisDeadLetterQueue(client, config));
    }

    /**
     * @param recreateGroup creates this loop's consumer group again when the broker has lost it.
     *     It comes from the caller for the reason {@link #start()} gives: the offset is the
     *     caller's to choose. It must be idempotent, since another loop may get there first.
     */
    ConsumerLoop(String streamKey, String consumerGroup, String consumerName,
                 MessageHandler handler, Runnable recreateGroup,
                 RedisStreamClient client, RedisMessagingConfig config,
                 AgenorTelemetry telemetry, RedisDeadLetterQueue deadLetters) {
        this.streamKey     = streamKey;
        this.consumerGroup = consumerGroup;
        this.consumer      = Consumer.from(consumerGroup, consumerName);
        this.handler       = handler;
        this.recreateGroup = recreateGroup;
        this.client        = client;
        this.config        = config;
        this.telemetry     = telemetry != null ? telemetry : AgenorTelemetry.noop();
        this.deadLetters   = deadLetters;
    }

    /**
     * Starts the blocking read loop on a virtual thread.
     *
     * <p>The consumer group must already exist: the caller creates it, because the
     * offset it starts at is a property of what the stream is for and not of the loop.
     * A topic group starts at {@code $} — a subscriber asks for what is published from
     * now on. A node's inbound group starts at {@code 0}, because its entries are
     * addressed to an agent rather than to a subscription, and one written before the
     * group existed would otherwise be skipped permanently.
     *
     * <p>The connection is opened here, on the caller's thread, and handed to the loop. A
     * failure to connect therefore reaches whoever subscribed, instead of ending an
     * unobserved thread and leaving a subscription that is alive by every signal and delivers
     * nothing. The loop stays stopped, so a later {@code start()} tries again.
     */
    void start() {
        if (!running.compareAndSet(false, true)) return;
        StatefulRedisConnection<String, String> conn;
        try {
            conn = client.newConsumerConnection();
        } catch (RuntimeException e) {
            running.set(false);
            throw e;
        }
        loopThread = Thread.startVirtualThread(() -> run(conn));
    }

    /**
     * Stops the loop and waits, for a bounded time, until its thread has closed the connection,
     * so that closing the client afterwards cannot pull it from under a running loop. One block
     * of {@code XREADGROUP} is the longest the thread can be away from its {@code running} check.
     * Called from the loop's own thread — a handler cancelling its own subscription — it does
     * not wait: a thread cannot join itself.
     */
    void stop() {
        running.set(false);
        var t = loopThread;
        if (t == null) return;
        t.interrupt();
        if (t == Thread.currentThread()) return;
        try {
            t.join(config.readBlockTimeoutMs() + 1_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void run(StatefulRedisConnection<String, String> conn) {
        try {
            loop(conn);
        } finally {
            conn.close();
        }
    }

    @SuppressWarnings("unchecked")
	private void loop(StatefulRedisConnection<String, String> conn) {
        var readArgs = XReadArgs.Builder.count(10).block(Duration.ofMillis(config.readBlockTimeoutMs()));
        var offset   = XReadArgs.StreamOffset.<String>lastConsumed(streamKey);
        var cmds     = conn.sync();

        readOwnPending(cmds);
        long lastClaimAt = System.currentTimeMillis();

        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                var messages = cmds.xreadgroup(consumer, readArgs, offset);
                if (messages != null) {
                    for (var m : messages) processMessage(m);
                }

                // XREADGROUP with lastConsumed only ever returns entries nobody has read yet.
                // Anything left unacknowledged sits in the Pending Entries List and would stay
                // there forever without this pass, which is what made redelivery and the DLQ
                // unreachable no matter what a handler did.
                long now = System.currentTimeMillis();
                if (now - lastClaimAt >= config.pendingEntriesTimeoutMs()) {
                    lastClaimAt = now;
                    reclaimPending(cmds);
                }
            } catch (Exception e) {
                if (!running.get() || Thread.currentThread().isInterrupted()) break;
                if (isGroupLost(e) && restoreGroup()) continue;
                log.warn("Transient error in consumer loop for '{}': {}", streamKey, e.getMessage());
                try {
                    Thread.sleep(1_000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        log.debug("Consumer loop stopped for stream '{}'", streamKey);
    }

    /**
     * Delivers, once at start, the entries this consumer had read and not acknowledged: what a
     * node that stopped or died mid-handling left in the PEL under its own name.
     *
     * <p>{@code XREADGROUP ... >} never returns those again, and {@link #reclaimPending} reaches
     * them only once they have been idle for {@code pendingEntriesTimeoutMs} — 30 s by default,
     * on a first pass that runs that long after start. Reading from an explicit id returns this
     * consumer's own pending entries after it, idle or not, so a node restarting under the same
     * {@code nodeId} picks up its work at once. Entries pending under another consumer's name
     * are not returned, and stay with the reclaim.
     *
     * <p>Only at start: later, an entry pending under this name is one whose handler failed in
     * this process, and reading it at once would skip the wait the reclaim timeout gives it.
     * A failure here is logged and left to the reclaim, which covers the same entries later.
     */
    @SuppressWarnings("unchecked")
    private void readOwnPending(io.lettuce.core.api.sync.RedisCommands<String, String> cmds) {
        var args   = XReadArgs.Builder.count(10);
        var cursor = "0-0";
        int count  = 0;
        try {
            while (running.get() && !Thread.currentThread().isInterrupted()) {
                var entries = cmds.xreadgroup(consumer, args,
                        XReadArgs.StreamOffset.from(streamKey, cursor));
                if (entries == null || entries.isEmpty()) {
                    break;
                }
                for (var m : entries) {
                    processMessage(m);
                    cursor = m.getId();
                    count++;
                }
            }
        } catch (Exception e) {
            log.warn("Could not read pending entries of '{}' on start: {}; the reclaim will "
                    + "deliver them after {}ms", streamKey, e.getMessage(),
                    config.pendingEntriesTimeoutMs());
            return;
        }
        if (count > 0) {
            log.info("Delivered {} entr(ies) left pending on '{}' by a previous run of this node",
                    count, streamKey);
        }
    }

    private static boolean isGroupLost(Exception e) {
        return e instanceof RedisCommandExecutionException
                && e.getMessage() != null
                && e.getMessage().startsWith("NOGROUP");
    }

    /**
     * Recreates a group the broker no longer has. Retrying the read cannot cure this: the groups
     * are made once, at subscribe time, and sending goes on succeeding because {@code XADD}
     * recreates the stream, so without this the loop fails for as long as the process lives.
     *
     * <p>A broker that lost the group has lost what the group had pending too, and how much cannot
     * be known from here, hence ERROR for a state the loop itself repairs.
     *
     * @return whether the group is back; if not, the caller carries on as for any transient
     *     error, and the next read comes back here
     */
    private boolean restoreGroup() {
        try {
            recreateGroup.run();
            log.error("Consumer group '{}' on '{}' was gone, so the broker lost its data: group "
                    + "recreated, and entries it had not yet delivered or had pending are lost",
                    consumerGroup, streamKey);
            return true;
        } catch (RuntimeException e) {
            log.warn("Could not recreate consumer group '{}' on '{}': {}",
                    consumerGroup, streamKey, e.getMessage());
            return false;
        }
    }

    /**
     * Reclaims entries this group left unacknowledged for longer than
     * {@code pendingEntriesTimeoutMs} and puts them back through {@link #processMessage}, which
     * is where the delivery-attempt count and the dead-letter hop live.
     *
     * <p>Reclaiming from {@code 0-0} each pass covers entries abandoned by a consumer that died
     * as well as ones this consumer failed to handle. A restarted node's own pending work does
     * not wait for this pass: {@link #readOwnPending} delivers it on start.
     */
    private void reclaimPending(io.lettuce.core.api.sync.RedisCommands<String, String> cmds) {
        try {
            var args = new XAutoClaimArgs<String>()
                    .consumer(consumer)
                    .minIdleTime(Duration.ofMillis(config.pendingEntriesTimeoutMs()))
                    .startId("0-0")
                    .count(10);
            var claimed = cmds.xautoclaim(streamKey, args);
            if (claimed == null || claimed.getMessages().isEmpty()) {
                return;
            }
            log.debug("Reclaimed {} pending entr(ies) on '{}' idle longer than {}ms",
                    claimed.getMessages().size(), streamKey, config.pendingEntriesTimeoutMs());
            for (var m : claimed.getMessages()) {
                processMessage(m);
            }
        } catch (Exception e) {
            log.warn("Pending-entry reclaim failed for '{}': {}", streamKey, e.getMessage());
        }
    }

    /**
     * Sends an exhausted entry to the dead-letter queue and acknowledges it off the source
     * stream, in that order: acknowledging first would drop the entry if the write failed.
     *
     * <p>The reason recorded is the failure of the <em>last</em> attempt. An entry that could
     * not even be decoded has no message to carry, so it is acknowledged with an error rather
     * than dead-lettered — there is nothing to reconstruct on the other side.
     */
    private void deadLetter(StreamMessage<String, String> streamMsg, String entryId) {
        var failure = lastFailure.remove(entryId);
        var reason  = failure != null
                ? failure
                : "delivery failed " + config.maxDeliveryAttempts() + " time(s)";
        try {
            var msg = MessageCodec.decode(streamMsg.getBody());
            deadLetters.record(streamKey, entryId,
                    new DeadLetter(msg, reason, msg.receiverId(),
                            config.maxDeliveryAttempts(), Instant.now()));
        } catch (Exception e) {
            log.error("Stream entry {} on '{}' could not be decoded and cannot be dead-lettered: {}",
                    entryId, streamKey, e.getMessage(), e);
        }
        client.xack(streamKey, consumerGroup, entryId);
    }

    // package-private for testing
    void processMessage(StreamMessage<String, String> streamMsg) {
        var entryId  = streamMsg.getId();
        if (handledNotAcked.contains(entryId)) {
            // Handled already: what failed was the acknowledgement, so only that is retried. It
            // is not another delivery attempt either, or a handled message could be dead-lettered.
            acknowledge(entryId);
            return;
        }
        int attempts = deliveryAttempts
                .computeIfAbsent(entryId, k -> new AtomicInteger(0))
                .incrementAndGet();

        if (attempts > config.maxDeliveryAttempts()) {
            log.error("Stream entry {} exceeded {} delivery attempts; moving to DLQ",
                    entryId, config.maxDeliveryAttempts());
            deadLetter(streamMsg, entryId);
            deliveryAttempts.remove(entryId);
            return;
        }

        try {
            var msg = MessageCodec.decode(streamMsg.getBody());

            var span = telemetry.spanBuilder("message.receive")
                    .setAttribute("message.id",             orEmpty(msg.id()))
                    .setAttribute("message.topic",          orEmpty(msg.topic()))
                    .setAttribute("agent.sender",           orEmpty(msg.senderId()))
                    .setAttribute("message.receiver",       orEmpty(msg.receiverId()))
                    .setAttribute("message.correlation_id", orEmpty(msg.correlationId()))
                    .setAttribute("conversation.id",
                            orEmpty(msg.headers().get(DialogueMessage.CONVERSATION_ID_HEADER)))
                    .setAttribute("transport.type",         "redis")
                    .startSpan();
            try (var scope = span.makeCurrent()) {
                handler.handle(msg).join();
                span.setStatus(SpanStatus.OK);
            } catch (Throwable e) {
                span.recordException(e).setStatus(SpanStatus.ERROR);
                throw e;
            } finally {
                span.end();
            }

            deliveryAttempts.remove(entryId);
            lastFailure.remove(entryId);
        } catch (Throwable e) {
            // Throwable, not Exception: an Error a handler throws directly would otherwise end
            // this thread, and with it all reading from the stream, without a word in the log.
            var cause = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
            var detail = cause.getMessage();
            lastFailure.put(entryId, cause.getClass().getSimpleName()
                    + (detail == null || detail.isBlank() ? "" : ": " + detail));
            log.warn("Handler failed for entry {} on '{}' (attempt {}/{}): {}",
                    entryId, streamKey, attempts, config.maxDeliveryAttempts(), e.getMessage());
            // No XACK — entry stays in PEL and will be redelivered after pendingEntriesTimeoutMs
            return;
        }
        // Outside the handler's try, deliberately. An XACK the broker does not answer used to read
        // as a failed handler: the entry was reclaimed, the handler ran again on a message it had
        // already handled, and past maxDeliveryAttempts the message was dead-lettered.
        handledNotAcked.add(entryId);
        acknowledge(entryId);
    }

    /**
     * Acknowledges an entry whose handler has succeeded. If the broker does not answer, the entry
     * stays pending and is reclaimed later, when {@link #processMessage} sees it in
     * {@code handledNotAcked} and comes back here instead of handling it again.
     */
    private void acknowledge(String entryId) {
        try {
            client.xack(streamKey, consumerGroup, entryId);
            handledNotAcked.remove(entryId);
        } catch (Exception e) {
            log.warn("Entry {} on '{}' was handled but not acknowledged ({}); it will be "
                    + "acknowledged when reclaimed, without being handled again",
                    entryId, streamKey, e.getMessage());
        }
    }

    private static String orEmpty(String s) { return s != null ? s : ""; }
}
