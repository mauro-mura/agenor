package dev.agenor.runtime.dialogue;

import dev.agenor.core.Message;
import dev.agenor.core.deadletter.DeadLetter;
import dev.agenor.core.dialogue.DialogueHandler;
import dev.agenor.core.dialogue.DialogueMessage;
import dev.agenor.core.dialogue.Performative;
import dev.agenor.runtime.AgenorRuntime;
import dev.agenor.runtime.agent.BaseAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A dialogue request carries the end of its sender's wait, and its receiver does not handle it
 * once that has passed. In memory, through an assembled runtime and the agent's mailbox.
 *
 * <p>The case this exists for needs a durable mailbox: a request that waits on Redis while its
 * node is down, and runs when the node comes back, after the sender was told it timed out. That
 * half is {@code RequestDeadlineRedisIT} in {@code agenor-examples}. Here a message with a
 * deadline already in the past stands for it.
 */
@DisplayName("DialogueCapability: a request past its deadline is dead-lettered, not handled")
class DialogueDeadlineTest {

    private AgenorRuntime runtime;
    private WorkerAgent worker;
    private ClientAgent client;

    @BeforeEach
    void startRuntime() {
        worker = new WorkerAgent();
        client = new ClientAgent();
        runtime = AgenorRuntime.builder().build();
        runtime.registerAgent(worker);
        runtime.registerAgent(client);
        runtime.start().join();
    }

    @AfterEach
    void tearDown() {
        if (runtime != null && runtime.isRunning()) {
            runtime.stop().join();
        }
    }

    @Test
    @Timeout(10)
    @DisplayName("request() writes now + timeout into the deadline header")
    void requestCarriesItsDeadline() throws Exception {
        Instant before = Instant.now();
        DialogueMessage reply = client.dialogue
                .request("worker", "work", Duration.ofSeconds(7))
                .get(5, TimeUnit.SECONDS);
        Instant after = Instant.now();

        assertThat(reply.performative()).isEqualTo(Performative.INFORM);
        DialogueMessage received = worker.handled.poll(1, TimeUnit.SECONDS);
        assertThat(received).isNotNull();
        Instant deadline = Instant.parse(
                (String) received.metadata().get(DialogueMessage.DEADLINE_HEADER));
        assertThat(deadline).isBetween(before.plusSeconds(7), after.plusSeconds(7));
    }

    @Test
    @Timeout(10)
    @DisplayName("query() carries a deadline too")
    void queryCarriesItsDeadline() throws Exception {
        client.dialogue.query("worker", "what", Duration.ofSeconds(5)).get(5, TimeUnit.SECONDS);

        DialogueMessage received = worker.handled.poll(1, TimeUnit.SECONDS);
        assertThat(received).isNotNull();
        assertThat(received.metadata()).containsKey(DialogueMessage.DEADLINE_HEADER);
    }

    @Test
    @Timeout(10)
    @DisplayName("callForProposals() writes the call's deadline on each CFP")
    void cfpCarriesTheCallsDeadline() throws Exception {
        Instant before = Instant.now();
        client.dialogue.getConversationManager()
                .callForProposals(List.of("worker"), "task", Duration.ofSeconds(4))
                .get(6, TimeUnit.SECONDS);

        DialogueMessage received = worker.handled.poll(1, TimeUnit.SECONDS);
        assertThat(received).isNotNull();
        assertThat(received.performative()).isEqualTo(Performative.CFP);
        Instant deadline = Instant.parse(
                (String) received.metadata().get(DialogueMessage.DEADLINE_HEADER));
        assertThat(deadline).isAfterOrEqualTo(before.plusSeconds(4));
    }

    @Test
    @Timeout(10)
    @DisplayName("a request whose deadline has passed reaches no handler and is dead-lettered")
    void expiredRequestIsDeadLettered() throws Exception {
        Instant deadline = Instant.now().minusSeconds(1);
        Message late = request("late").toMessage(deadline);

        runtime.getMessageDispatcher().sendTo(late).join();

        List<DeadLetter> recorded = awaitDeadLetters();
        assertThat(recorded).hasSize(1);
        DeadLetter deadLetter = recorded.getFirst();
        assertThat(deadLetter.message().id()).isEqualTo(late.id());
        assertThat(deadLetter.recipientId()).isEqualTo("worker");
        assertThat(deadLetter.attempts()).isEqualTo(1);
        assertThat(deadLetter.reason()).contains("deadline " + deadline).contains("no handler ran");
        assertThat(worker.handled.poll(300, TimeUnit.MILLISECONDS)).isNull();
        // No conversation was opened on the receiving side for a request nobody waits on
        assertThat(worker.dialogue.getConversationManager()
                .getConversation(late.headers().get(DialogueMessage.CONVERSATION_ID_HEADER)))
                .isEmpty();
    }

    @Test
    @Timeout(10)
    @DisplayName("a request whose deadline is still ahead is handled")
    void requestWithinItsDeadlineIsHandled() throws Exception {
        Message onTime = request("on time").toMessage(Instant.now().plusSeconds(30));

        runtime.getMessageDispatcher().sendTo(onTime).join();

        DialogueMessage received = worker.handled.poll(2, TimeUnit.SECONDS);
        assertThat(received).isNotNull();
        assertThat(received.content()).isEqualTo("on time");
        assertThat(runtime.getDeadLetterQueue().recent(10)).isEmpty();
    }

    @Test
    @Timeout(10)
    @DisplayName("a deadline header that is not an instant is ignored, and the request handled")
    void unparseableDeadlineIsIgnored() throws Exception {
        Message base = request("odd header").toMessage();
        Message odd = Message.builder()
                .id(base.id())
                .senderId(base.senderId())
                .receiverId(base.receiverId())
                .content(base.content())
                .timestamp(base.timestamp())
                .headers(base.headers())
                .header(DialogueMessage.DEADLINE_HEADER, "tomorrow")
                .build();

        runtime.getMessageDispatcher().sendTo(odd).join();

        DialogueMessage received = worker.handled.poll(2, TimeUnit.SECONDS);
        assertThat(received).isNotNull();
        assertThat(received.content()).isEqualTo("odd header");
        assertThat(runtime.getDeadLetterQueue().recent(10)).isEmpty();
    }

    @Test
    @DisplayName("toMessage() writes no deadline, toMessage(null) neither")
    void noDeadlineUnlessGiven() {
        assertThat(request("x").toMessage().headers())
                .doesNotContainKey(DialogueMessage.DEADLINE_HEADER);
        assertThat(request("x").toMessage(null).headers())
                .doesNotContainKey(DialogueMessage.DEADLINE_HEADER);
    }

    private static DialogueMessage request(String content) {
        return DialogueMessage.builder()
                .conversationId("conv-" + System.nanoTime())
                .senderId("client")
                .receiverId("worker")
                .performative(Performative.REQUEST)
                .content(content)
                .build();
    }

    /** Delivery runs on a detached virtual thread, so nothing upstream can be joined on. */
    private List<DeadLetter> awaitDeadLetters() throws InterruptedException {
        var until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < until) {
            var recorded = runtime.getDeadLetterQueue().recent(10);
            if (!recorded.isEmpty()) return recorded;
            Thread.sleep(10);
        }
        return runtime.getDeadLetterQueue().recent(10);
    }

    static class WorkerAgent extends BaseAgent {

        final DialogueCapability dialogue = new DialogueCapability(this);
        final BlockingQueue<DialogueMessage> handled = new LinkedBlockingQueue<>();

        WorkerAgent() {
            super("worker", "Worker");
        }

        @DialogueHandler(performatives = {Performative.REQUEST, Performative.QUERY})
        public void answer(DialogueMessage msg) {
            handled.add(msg);
            dialogue.inform(msg, "done");
        }

        @DialogueHandler(performatives = Performative.CFP)
        public void bid(DialogueMessage msg) {
            handled.add(msg);
            dialogue.propose(msg, 1);
        }
    }

    static class ClientAgent extends BaseAgent {

        final DialogueCapability dialogue = new DialogueCapability(this);

        ClientAgent() {
            super("client", "Client");
        }
    }
}
