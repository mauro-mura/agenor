package dev.agenor.examples.distributed;

import dev.agenor.adapters.a2a.AgenorAgentExecutor;
import dev.agenor.adapters.messaging.redis.RedisMessagingFactory;
import dev.agenor.adapters.persistence.directory.JdbcAgentDirectory;
import dev.agenor.adapters.persistence.directory.JdbcDirectoryConfig;
import dev.agenor.core.deadletter.DeadLetter;
import dev.agenor.core.dialogue.DialogueHandler;
import dev.agenor.core.dialogue.DialogueMessage;
import dev.agenor.core.dialogue.Performative;
import dev.agenor.runtime.AgenorRuntime;
import dev.agenor.runtime.agent.BaseAgent;
import dev.agenor.runtime.dialogue.DialogueCapability;
import io.a2a.server.agentexecution.RequestContext;
import io.a2a.server.events.EventQueue;
import io.a2a.spec.Event;
import io.a2a.spec.TaskState;
import io.a2a.spec.TaskStatusUpdateEvent;
import io.a2a.spec.TextPart;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mockito.ArgumentCaptor;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A request that waits on Redis while its node is down, and comes due after its sender gave up.
 *
 * <p>Node 1 holds the client and an A2A executor; node 2 holds the worker. Node 2 goes away
 * without stopping, its directory row left in place, as a crashed process leaves it. Node 1 then
 * sends three things to the worker: a {@code request} with a one-second timeout, an A2A task with
 * the same timeout, and a {@code request} with a minute. The first two fail on node 1. Node 2
 * comes back under the same {@code nodeId}, so its consumers read what waited in its stream.
 *
 * <p>Up to 0.42.0 the worker ran all three: the two the client had already been told had failed,
 * and the A2A client, retrying on {@code failed}, would have had the task done twice. Now the
 * first two carry a deadline that has passed, and land in the Redis dead-letter stream without
 * reaching the handler. The minute-long request is the control: it shows the restarted node did
 * read the waiting mail, so an empty handler log is not a node that read nothing.
 *
 * <p>Enable with: {@code mvn verify -Dintegration.tests.enabled=true -pl agenor-examples}
 */
@Testcontainers
@EnabledIfSystemProperty(named = "integration.tests.enabled", matches = "true")
@EnabledIfDockerAvailable
@DisplayName("A request past its deadline on a node that comes back (PostgreSQL + Valkey)")
class RequestDeadlineRedisIT {

    private static final Duration SHORT = Duration.ofSeconds(1);
    private static final Duration WAIT = Duration.ofSeconds(20);

    @Container
    static GenericContainer<?> postgres = new GenericContainer<>("postgres:16-alpine")
            .withExposedPorts(5432)
            .withEnv("POSTGRES_DB", "agenor_test")
            .withEnv("POSTGRES_USER", "agenor")
            .withEnv("POSTGRES_PASSWORD", "agenor_test")
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2))
            .withStartupTimeout(Duration.ofSeconds(60));

    @Container
    static GenericContainer<?> valkey = new GenericContainer<>("valkey/valkey:8")
            .withExposedPorts(6379)
            .withStartupTimeout(Duration.ofSeconds(60));

    private String redisUri;
    private JdbcDirectoryConfig directoryConfig;
    private String prefix;

    private RedisMessagingFactory factory1;
    private JdbcAgentDirectory directory1;
    private AgenorRuntime runtime1;
    private ClientAgent client;

    /** Node 2 before the crash: never stopped, only cut off from the transport. */
    private RedisMessagingFactory crashedFactory;
    private JdbcAgentDirectory crashedDirectory;
    private AgenorRuntime crashedRuntime;

    /** Node 2 after it comes back. */
    private RedisMessagingFactory factory2;
    private JdbcAgentDirectory directory2;
    private AgenorRuntime runtime2;

    @BeforeEach
    void setUp() {
        redisUri = "redis://" + valkey.getHost() + ":" + valkey.getMappedPort(6379);
        var jdbcUrl = "jdbc:postgresql://" + postgres.getHost() + ":"
                + postgres.getMappedPort(5432) + "/agenor_test";
        directoryConfig = JdbcDirectoryConfig.of(jdbcUrl, "agenor", "agenor_test");
        prefix = "deadline-it-" + System.nanoTime();

        factory1 = factory("node-1");
        directory1 = JdbcAgentDirectory.create(directoryConfig);
        runtime1 = runtime(factory1, directory1);
        client = new ClientAgent();
        runtime1.registerAgent(client);
        runtime1.start().join();
    }

    @AfterEach
    void tearDown() {
        stopQuietly(runtime1);
        stopQuietly(crashedRuntime);
        stopQuietly(runtime2);
        for (var factory : new RedisMessagingFactory[]{factory1, crashedFactory, factory2}) {
            if (factory != null) factory.close();
        }
        for (var directory : new JdbcAgentDirectory[]{directory1, crashedDirectory, directory2}) {
            if (directory != null) directory.close();
        }
    }

    @Test
    @DisplayName("requests that came due while the node was down are dead-lettered, not run")
    void expiredRequestsAreDeadLetteredOnRestart() throws Exception {
        // Node 2 starts, then goes away with its directory row still pointing at it
        crashedFactory = factory("node-2");
        crashedDirectory = JdbcAgentDirectory.create(directoryConfig);
        crashedRuntime = runtime(crashedFactory, crashedDirectory);
        crashedRuntime.registerAgent(new WorkerAgent());
        crashedRuntime.start().join();
        awaitResolvable("worker");
        crashedFactory.close();
        crashedFactory = null;

        // Three requests wait in node 2's stream; the two short ones fail on node 1
        CompletableFuture<DialogueMessage> late =
                client.dialogue.request("worker", "late request", SHORT);
        CompletableFuture<DialogueMessage> onTime =
                client.dialogue.request("worker", "on-time request", Duration.ofMinutes(1));
        var executor = new AgenorAgentExecutor("worker", runtime1.getMessageDispatcher(),
                runtime1.getAgentDirectory(), SHORT);
        EventQueue queue = mock(EventQueue.class);
        executor.execute(context("task-" + prefix, "late task"), queue);

        assertThatThrownBy(() -> late.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .cause().isInstanceOf(TimeoutException.class);
        assertThat(lastState(queue)).isEqualTo(TaskState.FAILED);

        // Node 2 comes back under the same nodeId, and reads what waited for it
        factory2 = factory("node-2");
        directory2 = JdbcAgentDirectory.create(directoryConfig);
        runtime2 = AgenorRuntime.builder()
                .messageDispatcher(factory2.messageDispatcher(directory2::resolver))
                .agentRegistry(directory2.registry())
                .agentDiscovery(directory2.discovery())
                .agentResolver(directory2.resolver())
                .deadLetterQueue(factory2.deadLetterQueue())
                .build();
        var worker = new WorkerAgent();
        runtime2.registerAgent(worker);
        runtime2.start().join();

        // The control: the waiting mail was read, and the one still awaited was answered
        DialogueMessage reply = onTime.get(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertThat(reply.content()).isEqualTo("worker did: on-time request");

        // The two that came due reached no handler and are in the Redis dead-letter stream
        List<DeadLetter> deadLetters = awaitDeadLetters(factory2, 2);
        assertThat(deadLetters)
                .extracting(dl -> String.valueOf(dl.message().content()))
                .containsExactlyInAnyOrder("late request", "late task");
        assertThat(deadLetters)
                .allSatisfy(dl -> {
                    assertThat(dl.recipientId()).isEqualTo("worker");
                    assertThat(dl.reason()).contains("passed before delivery");
                });
        assertThat(worker.handled).containsExactly("on-time request");
    }

    private RedisMessagingFactory factory(String node) {
        return RedisMessagingFactory.builder()
                .uri(redisUri).nodeId(prefix + "-" + node).consumerGroupPrefix(prefix)
                .readBlockTimeoutMs(500)
                .build();
    }

    private static AgenorRuntime runtime(RedisMessagingFactory factory, JdbcAgentDirectory directory) {
        return AgenorRuntime.builder()
                .messageDispatcher(factory.messageDispatcher(directory::resolver))
                .agentRegistry(directory.registry())
                .agentDiscovery(directory.discovery())
                .agentResolver(directory.resolver())
                .build();
    }

    private static void stopQuietly(AgenorRuntime runtime) {
        if (runtime == null || !runtime.isRunning()) return;
        try {
            runtime.stop().get(10, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // The crashed node's transport is already closed; what its stop says is not the test
        }
    }

    private void awaitResolvable(String agentId) throws InterruptedException {
        var until = Instant.now().plus(WAIT);
        while (Instant.now().isBefore(until)) {
            var found = runtime1.getAgentDirectory().resolveEndpoint(agentId).join();
            if (found.isPresent() && !found.get().nodeId().isBlank()) return;
            Thread.sleep(200);
        }
        throw new AssertionError("Agent '" + agentId + "' never became resolvable from node 1");
    }

    private static List<DeadLetter> awaitDeadLetters(RedisMessagingFactory factory, int count)
            throws InterruptedException {
        var until = Instant.now().plus(WAIT);
        List<DeadLetter> recorded = List.of();
        while (Instant.now().isBefore(until)) {
            recorded = factory.deadLetterQueue().recent(10);
            if (recorded.size() >= count) return recorded;
            Thread.sleep(100);
        }
        return recorded;
    }

    private static TaskState lastState(EventQueue queue) {
        ArgumentCaptor<Event> events = ArgumentCaptor.forClass(Event.class);
        verify(queue, atLeastOnce()).enqueueEvent(events.capture());
        List<TaskStatusUpdateEvent> statuses = events.getAllValues().stream()
                .filter(TaskStatusUpdateEvent.class::isInstance)
                .map(TaskStatusUpdateEvent.class::cast)
                .toList();
        return statuses.get(statuses.size() - 1).getStatus().state();
    }

    private static RequestContext context(String taskId, String text) {
        RequestContext context = mock(RequestContext.class);
        when(context.getTaskId()).thenReturn(taskId);
        when(context.getContextId()).thenReturn("ctx-" + taskId);
        when(context.getMessage()).thenReturn(new io.a2a.spec.Message.Builder()
                .messageId("msg-" + taskId)
                .role(io.a2a.spec.Message.Role.USER)
                .parts(List.of(new TextPart(text, null)))
                .build());
        return context;
    }

    /** Answers each REQUEST with an INFORM, and keeps the content of each one it handled. */
    public static class WorkerAgent extends BaseAgent {

        private final DialogueCapability dialogue = new DialogueCapability(this);
        final List<String> handled = new CopyOnWriteArrayList<>();

        WorkerAgent() {
            super("worker", "worker");
        }

        @DialogueHandler(performatives = Performative.REQUEST)
        public void handle(DialogueMessage msg) {
            handled.add(String.valueOf(msg.content()));
            dialogue.inform(msg, "worker did: " + msg.content());
        }
    }

    public static class ClientAgent extends BaseAgent {

        final DialogueCapability dialogue = new DialogueCapability(this);

        ClientAgent() {
            super("client", "client");
        }
    }
}
