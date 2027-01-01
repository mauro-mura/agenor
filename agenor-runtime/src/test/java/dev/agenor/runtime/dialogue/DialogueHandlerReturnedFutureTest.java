package dev.agenor.runtime.dialogue;

import dev.agenor.core.dialogue.DialogueHandler;
import dev.agenor.core.dialogue.DialogueMessage;
import dev.agenor.core.dialogue.Performative;
import dev.agenor.core.mailbox.MailboxConfig;
import dev.agenor.core.mailbox.OverflowPolicy;
import dev.agenor.runtime.AgenorRuntime;
import dev.agenor.runtime.agent.BaseAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A {@code @DialogueHandler} that returns a future is running until that future completes: it
 * counts against the mailbox's bound on concurrent handlers, and an orderly stop waits for it.
 *
 * <p>Until 0.44.0 the future was discarded, so both ended when the method returned. What happens
 * when it fails is in {@link DialogueHandlerFailureTest}; the stop on Redis is
 * {@code DialogueReplyDuringStopIT} in {@code agenor-examples}.
 */
@DisplayName("DialogueCapability: a handler runs until the future it returns completes")
class DialogueHandlerReturnedFutureTest {

    private AgenorRuntime runtime;
    private AsyncWorker worker;
    private Client client;

    @AfterEach
    void tearDown() {
        if (runtime != null && runtime.isRunning()) {
            runtime.stop().join();
        }
    }

    @Test
    @Timeout(10)
    @DisplayName("it counts against maxConcurrentHandlers")
    void returnedFutureCountsAgainstTheHandlerBound() throws Exception {
        start(1);

        var first = client.dialogue.request(AsyncWorker.ID, "first", Duration.ofSeconds(8));
        Work running = worker.started.poll(2, TimeUnit.SECONDS);
        assertThat(running).isNotNull();
        var second = client.dialogue.request(AsyncWorker.ID, "second", Duration.ofSeconds(8));

        assertThat(worker.started.poll(500, TimeUnit.MILLISECONDS))
                .as("a second handler started while the only permit was taken").isNull();

        running.done().complete(null);
        Work next = worker.started.poll(2, TimeUnit.SECONDS);
        assertThat(next).as("the second handler, once the first is done").isNotNull();
        next.done().complete(null);

        assertThat(first.get(2, TimeUnit.SECONDS).content()).isEqualTo("done: first");
        assertThat(second.get(2, TimeUnit.SECONDS).content()).isEqualTo("done: second");
    }

    @Test
    @Timeout(10)
    @DisplayName("an orderly stop waits for it, so its reply is sent")
    void orderlyStopWaitsForTheReturnedFuture() throws Exception {
        start(64);

        var reply = client.dialogue.request(AsyncWorker.ID, "work", Duration.ofSeconds(8));
        Work running = worker.started.poll(2, TimeUnit.SECONDS);
        assertThat(running).isNotNull();

        var stopped = worker.stop();
        running.done().completeOnTimeout(null, 500, TimeUnit.MILLISECONDS);

        stopped.get(8, TimeUnit.SECONDS);
        assertThat(reply.get(1, TimeUnit.SECONDS).content()).isEqualTo("done: work");
    }

    private void start(int maxConcurrentHandlers) {
        worker = new AsyncWorker(maxConcurrentHandlers);
        client = new Client();
        runtime = AgenorRuntime.builder().build();
        runtime.registerAgent(worker);
        runtime.registerAgent(client);
        runtime.start().join();
    }

    /** One request being handled, and the future that stands for the work behind it. */
    private record Work(DialogueMessage request, CompletableFuture<Void> done) {}

    static class AsyncWorker extends BaseAgent {

        static final String ID = "async-worker";

        final DialogueCapability dialogue = new DialogueCapability(this);
        final BlockingQueue<Work> started = new LinkedBlockingQueue<>();
        private final int maxConcurrentHandlers;

        AsyncWorker(int maxConcurrentHandlers) {
            super(ID, "Async Worker");
            this.maxConcurrentHandlers = maxConcurrentHandlers;
        }

        @Override
        protected MailboxConfig mailboxConfig() {
            return new MailboxConfig(16, OverflowPolicy.DROP_OLDEST, maxConcurrentHandlers);
        }

        @DialogueHandler(performatives = Performative.REQUEST)
        public CompletableFuture<Void> onRequest(DialogueMessage request) {
            var work = new Work(request, new CompletableFuture<>());
            started.add(work);
            return work.done().thenCompose(
                    ignored -> dialogue.inform(request, "done: " + request.content()));
        }
    }

    static class Client extends BaseAgent {

        final DialogueCapability dialogue = new DialogueCapability(this);

        Client() {
            super("client", "Client");
        }
    }
}
