package dev.agenor.core.messaging;

import dev.agenor.core.Message;
import dev.agenor.core.deadletter.DeadLetter;
import dev.agenor.core.deadletter.DeadLetterQueue;
import dev.agenor.core.exceptions.AgentNotFoundException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Reusable contract tests for {@link MessageDispatcher}.
 *
 * <p>Implement this interface in any test class that exercises a {@code MessageDispatcher}
 * backend. The concrete class provides the dispatcher via {@link #createDispatcher()} and
 * a way to pre-register an agent via {@link #registerAgent(String)}.
 *
 * <p>It lives in {@code agenor-core}, and is published in that module's {@code test-jar}, so
 * that every backend can reach it — the in-memory one in {@code agenor-runtime} and the Redis
 * one in {@code agenor-adapters} alike. The directory capability suites moved here first, for
 * the same reason (ADR-028 D-6).
 *
 * @since 0.20.0
 */
public interface MessageDispatcherContractTests {

    /** Creates a fresh dispatcher backed by the implementation under test. */
    MessageDispatcher createDispatcher();

    /**
     * Registers an agent in the backing directory so that {@code sendTo} can resolve it.
     * Called from within individual test methods after {@link #createDispatcher()}.
     */
    void registerAgent(String agentId);

    /**
     * Returns where the dispatcher under test records a message it gave up on.
     *
     * <p>Must be the same instance that dispatcher writes to: the point of the dead-letter
     * cases below is that both backends answer a failed handler the same way, and a fixture
     * handing back a different queue would assert nothing.
     *
     * @return the queue; never {@code null}
     * @since 0.32.0
     */
    DeadLetterQueue deadLetters();

    /**
     * How long a backend may take to record a dead letter.
     *
     * <p>In memory it is immediate. On a transport with redelivery the message has to exhaust
     * its attempts first, and how long that takes is that backend's configuration, not this
     * suite's business - so the backend says.
     *
     * @return the timeout; never {@code null}
     * @since 0.32.0
     */
    default Duration deadLetterTimeout() {
        return Duration.ofSeconds(5);
    }

    // -------------------------------------------------------------------------
    // TopicPublisher + TopicSubscriber
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("[Dispatcher] subscriber receives a published topic message")
    default void publish_deliversToTopicSubscriber() throws Exception {
        var dispatcher = createDispatcher();
        var latch = new CountDownLatch(1);
        var received = new AtomicReference<Message>();

        dispatcher.subscribeTopic("test.topic", msg -> {
            received.set(msg);
            latch.countDown();
            return CompletableFuture.completedFuture(null);
        });

        var msg = Message.builder().topic("test.topic").content("payload").build();
        dispatcher.publish(msg).join();

        assertThat(latch.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(received.get().content()).isEqualTo("payload");
    }

    @Test
    @DisplayName("[Dispatcher] publish to a topic with no subscribers completes normally")
    default void publish_noSubscriber_noOp() {
        var dispatcher = createDispatcher();
        var msg = Message.builder().topic("empty").content("x").build();
        assertThat(dispatcher.publish(msg)).succeedsWithin(2, TimeUnit.SECONDS);
    }

    @Test
    @DisplayName("[Dispatcher] unsubscribing a topic handler stops delivery")
    default void subscribeTopic_unsubscribe_stopsDelivery() throws Exception {
        var dispatcher = createDispatcher();
        var counter = new AtomicInteger(0);

        var sub = dispatcher.subscribeTopic("news", msg -> {
            counter.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        });

        dispatcher.publish(Message.builder().topic("news").content("1").build()).join();
        Thread.sleep(200);
        sub.unsubscribe();
        dispatcher.publish(Message.builder().topic("news").content("2").build()).join();
        Thread.sleep(200);

        assertThat(counter.get()).isEqualTo(1);
    }

    // -------------------------------------------------------------------------
    // DirectMessenger + DirectReceiver
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("[Dispatcher] sendTo delivers to the registered agent's receiver subscription")
    default void sendTo_registeredAgent_delivers() throws Exception {
        var dispatcher = createDispatcher();
        registerAgent("contract-agent");

        var latch = new CountDownLatch(1);
        var received = new AtomicReference<Message>();

        dispatcher.subscribeRecipient("contract-agent", msg -> {
            received.set(msg);
            latch.countDown();
            return CompletableFuture.completedFuture(null);
        });

        dispatcher.sendTo(
                Message.builder().receiverId("contract-agent").topic("direct").content("hello").build()).join();

        assertThat(latch.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(received.get().content()).isEqualTo("hello");
    }

    @Test
    @DisplayName("[Dispatcher] sendTo unknown agent completes exceptionally with AgentNotFoundException")
    default void sendTo_unknownAgent_agentNotFoundException() {
        var dispatcher = createDispatcher();
        var future = dispatcher.sendTo(
                Message.builder().receiverId("unknown-contract-agent").topic("direct").content("x").build());

        assertThatThrownBy(future::join).hasCauseInstanceOf(AgentNotFoundException.class);
    }

    // -------------------------------------------------------------------------
    // Dead-lettering (since 0.32.0)
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("[Dispatcher] a topic handler that throws sends its message to the dead-letter queue")
    default void publish_handlerThrows_deadLetters() throws Exception {
        var dispatcher = createDispatcher();
        dispatcher.subscribeTopic("orders.failing", msg -> {
            throw new IllegalStateException("handler exploded");
        });

        var msg = Message.builder().topic("orders.failing").content("payload").build();
        dispatcher.publish(msg).join();

        var recorded = awaitDeadLetter(msg.id());
        assertThat(recorded).isPresent();
        assertThat(recorded.get().reason()).contains("handler exploded");
        assertThat(recorded.get().attempts()).isGreaterThanOrEqualTo(1);
    }

    @Test
    @DisplayName("[Dispatcher] a direct-message handler that throws sends its message to the dead-letter queue")
    default void sendTo_handlerThrows_deadLetters() throws Exception {
        var dispatcher = createDispatcher();
        registerAgent("dead-letter-agent");
        dispatcher.subscribeRecipient("dead-letter-agent", msg -> {
            throw new IllegalStateException("receiver exploded");
        });

        var msg = Message.builder()
                .topic("task")
                .receiverId("dead-letter-agent")
                .content("payload")
                .build();
        // The sender's own future is deliberately not part of this contract: ADR-033 leaves
        // each transport free to decide whether sendTo waits on the recipient's handler.
        try {
            dispatcher.sendTo(msg).join();
        } catch (Exception expectedOnSomeBackends) {
            // ignored on purpose - see above
        }

        var recorded = awaitDeadLetter(msg.id());
        assertThat(recorded).isPresent();
        assertThat(recorded.get().reason()).contains("receiver exploded");
    }

    /**
     * An {@link Error} is a failed handler too: a class missing at runtime is the ordinary one.
     * The second message is the other half of the case. A consumer that reads for a whole topic
     * must survive the first.
     */
    @Test
    @DisplayName("[Dispatcher] a topic handler that throws an Error is dead-lettered, and delivery goes on")
    default void publish_handlerThrowsError_deadLettersAndGoesOn() throws Exception {
        var dispatcher = createDispatcher();
        var next = new CountDownLatch(1);
        dispatcher.subscribeTopic("orders.error", msg -> {
            if ("next".equals(msg.content())) {
                next.countDown();
                return CompletableFuture.completedFuture(null);
            }
            throw new NoClassDefFoundError("topic handler exploded");
        });

        var msg = Message.builder().topic("orders.error").content("payload").build();
        dispatcher.publish(msg).join();
        dispatcher.publish(Message.builder().topic("orders.error").content("next").build()).join();

        assertThat(next.await(5, TimeUnit.SECONDS)).as("the next message is delivered").isTrue();
        var recorded = awaitDeadLetter(msg.id());
        assertThat(recorded).isPresent();
        assertThat(recorded.get().reason()).contains("NoClassDefFoundError: topic handler exploded");
    }

    @Test
    @DisplayName("[Dispatcher] a direct-message handler that throws an Error is dead-lettered, and delivery goes on")
    default void sendTo_handlerThrowsError_deadLettersAndGoesOn() throws Exception {
        var dispatcher = createDispatcher();
        registerAgent("error-agent");
        var next = new CountDownLatch(1);
        dispatcher.subscribeRecipient("error-agent", msg -> {
            if ("next".equals(msg.content())) {
                next.countDown();
                return CompletableFuture.completedFuture(null);
            }
            throw new NoClassDefFoundError("receiver exploded");
        });

        var msg = Message.builder().topic("task").receiverId("error-agent").content("payload").build();
        // The failure may reach the sender through the future, never as a throw from sendTo
        var sent = dispatcher.sendTo(msg);
        try {
            sent.join();
        } catch (Exception expectedOnSomeBackends) {
            // ignored on purpose - see sendTo_handlerThrows_deadLetters
        }
        dispatcher.sendTo(Message.builder()
                .topic("task").receiverId("error-agent").content("next").build()).join();

        assertThat(next.await(5, TimeUnit.SECONDS)).as("the next message is delivered").isTrue();
        var recorded = awaitDeadLetter(msg.id());
        assertThat(recorded).isPresent();
        assertThat(recorded.get().reason()).contains("NoClassDefFoundError: receiver exploded");
    }

    // A direct message to a *registered but unsubscribed* agent is deliberately not a case
    // here, and the attempt to make it one is why. In memory the message has nowhere to go and
    // no second chance, so it is dead-lettered - see InMemoryDispatcherDeadLetterTest. On Redis
    // it is written to the node stream and simply waits there: the consumer loop starts on the
    // first subscribeRecipient, so the message is delivered when the agent starts, which
    // RedisMessageTransportIT pins. Requiring both to dead-letter would force the transport
    // that can still deliver the message to throw it away instead.

    @Test
    @DisplayName("[Dispatcher] a handler that succeeds dead-letters nothing")
    default void publish_handlerSucceeds_recordsNothing() throws Exception {
        var dispatcher = createDispatcher();
        var handled = new CountDownLatch(1);
        dispatcher.subscribeTopic("orders.ok", msg -> {
            handled.countDown();
            return CompletableFuture.completedFuture(null);
        });

        var msg = Message.builder().topic("orders.ok").content("payload").build();
        dispatcher.publish(msg).join();

        assertThat(handled.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(awaitDeadLetter(msg.id())).isEmpty();
    }

    /**
     * Polls until the message appears in the dead-letter queue, or the backend's timeout runs
     * out. Polling rather than a latch because recording happens inside the transport, on a
     * thread the test does not hold.
     */
    private Optional<DeadLetter> awaitDeadLetter(String messageId) throws InterruptedException {
        var deadline = System.nanoTime() + deadLetterTimeout().toNanos();
        while (true) {
            var match = deadLetters().recent(50).stream()
                    .filter(dl -> messageId.equals(dl.message().id()))
                    .findFirst();
            if (match.isPresent() || System.nanoTime() >= deadline) return match;
            Thread.sleep(50);
        }
    }
}
