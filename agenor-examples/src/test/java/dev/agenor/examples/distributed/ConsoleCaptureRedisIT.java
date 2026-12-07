package dev.agenor.examples.distributed;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.agenor.adapters.messaging.redis.RedisMessagingFactory;
import dev.agenor.core.Message;
import dev.agenor.core.annotations.AgenorMessageHandler;
import dev.agenor.core.dialogue.DialogueHandler;
import dev.agenor.core.dialogue.DialogueMessage;
import dev.agenor.core.dialogue.Performative;
import dev.agenor.runtime.AgenorRuntime;
import dev.agenor.runtime.agent.BaseAgent;
import dev.agenor.runtime.dialogue.DialogueCapability;
import dev.agenor.runtime.directory.InMemoryAgentDirectory;
import dev.agenor.tools.agents.MessageSnifferAgent;
import dev.agenor.tools.agents.SnifferSupport;
import dev.agenor.tools.console.JettyWebConsole;
import dev.agenor.tools.eval.EvaluationResult;
import dev.agenor.tools.eval.ScenarioBuilder;
import dev.agenor.tools.eval.ScenarioRunner;
import dev.agenor.tools.history.MessageHistoryService.StoredMessage;
import dev.agenor.tools.telemetry.MessageCaptureTelemetry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The console sees the traffic of a Redis node.
 *
 * <p>{@code MessageSnifferAgent}, and so {@code /api/messages}, captured through
 * {@code FilterableSubscriber}, which the Redis dispatcher does not implement: on Redis the
 * console showed nothing while the same agents in memory showed everything, the defect class of
 * rule 2. With a {@link MessageCaptureTelemetry} as the telemetry of the runtime and of the Redis
 * factory, the sniffer and {@code ScenarioRunner} capture from the receive spans instead.
 *
 * <p>Two runtimes on one Valkey: messages leave node 1 and reach an agent on node 2, where the
 * sniffer and the console run. What node 2 captures is addressing without payload, once per
 * message; the class Javadoc of {@link MessageCaptureTelemetry} gives the reasons.
 *
 * <p>Enable with: {@code mvn verify -Dintegration.tests.enabled=true -pl agenor-examples}
 */
@Testcontainers
@EnabledIfSystemProperty(named = "integration.tests.enabled", matches = "true")
@EnabledIfDockerAvailable
@DisplayName("Console capture over the Redis transport — integration tests (Valkey)")
class ConsoleCaptureRedisIT {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    @Container
    static GenericContainer<?> valkey = new GenericContainer<>("valkey/valkey:8")
            .withExposedPorts(6379)
            .withStartupTimeout(Duration.ofSeconds(60));

    private RedisMessagingFactory factory1;
    private RedisMessagingFactory factory2;
    private AgenorRuntime sender;
    private AgenorRuntime receiver;
    private JettyWebConsole console;
    private MessageSnifferAgent sniffer;
    private WorkerAgent worker;

    @BeforeEach
    void setUp() throws Exception {
        var redisUri = "redis://" + valkey.getHost() + ":" + valkey.getMappedPort(6379);
        // One directory in-process, as in MailboxCrossTransportIT: the subject is the capture,
        // and the two node ids still make every message travel through Redis streams.
        var directory = new InMemoryAgentDirectory();

        factory1 = RedisMessagingFactory.builder()
                .uri(redisUri).nodeId("console-node-1").consumerGroupPrefix("agenor-console").build();
        // The receive side's telemetry goes to its factory as well as its runtime: a topic
        // message reaches an @AgenorMessageHandler without the mailbox, so only the consumer
        // loop's message.receive sees it
        var capture = new MessageCaptureTelemetry();
        factory2 = RedisMessagingFactory.builder()
                .uri(redisUri).nodeId("console-node-2").consumerGroupPrefix("agenor-console")
                .telemetry(capture)
                .build();

        sender = AgenorRuntime.builder()
                .messageDispatcher(factory1.messageDispatcher(() -> directory))
                .agentRegistry(directory)
                .agentDiscovery(directory)
                .agentResolver(directory)
                .build();
        receiver = AgenorRuntime.builder()
                .messageDispatcher(factory2.messageDispatcher(() -> directory))
                .agentRegistry(directory)
                .agentDiscovery(directory)
                .agentResolver(directory)
                .telemetry(capture)
                .build();

        worker = new WorkerAgent();
        receiver.registerAgent(worker);
        console = JettyWebConsole.builder().port(freePort()).runtime(receiver).build();
        sniffer = SnifferSupport.register(receiver, console.getMessageHistory());

        sender.start().join();
        receiver.start().join();
        console.start().join();
        sniffer.setEventListener(console.getWebSocketHandler());
        awaitResolvable("worker");
    }

    @AfterEach
    void tearDown() {
        if (console != null) console.stop().join();
        if (sender != null && sender.isRunning()) sender.stop().join();
        if (receiver != null && receiver.isRunning()) receiver.stop().join();
        if (factory1 != null) factory1.close();
        if (factory2 != null) factory2.close();
    }

    @Test
    @DisplayName("/api/messages lists a direct message and a dialogue request that reached node 2")
    void consoleListsWhatTheNodeReceived() throws Exception {
        var direct = Message.builder()
                .topic("task.process").senderId("coordinator").receiverId("worker")
                .content("do work").build();
        var request = DialogueMessage.builder()
                .conversationId("conv-console-1").senderId("coordinator").receiverId("worker")
                .performative(Performative.REQUEST).content("ask something")
                .build().toMessage();

        sender.getMessageDispatcher().sendTo(direct).join();
        sender.getMessageDispatcher().sendTo(request).join();
        awaitUntil(() -> worker.received.size() == 2);

        JsonNode messages = awaitMessagesListed(direct.id(), request.id());
        JsonNode listedDirect = find(messages, direct.id()).orElseThrow();
        assertThat(listedDirect.get("senderId").asText()).isEqualTo("coordinator");
        assertThat(listedDirect.get("receiverId").asText()).isEqualTo("worker");
        assertThat(listedDirect.get("topic").asText()).isEqualTo("task.process");
        // Addressing only: the span carries no payload
        assertThat(listedDirect.get("payload").isNull()).isTrue();

        // The dialogue keeps its conversation, which is what the console groups by
        assertThat(console.getMessageHistory().findByConversation("conv-console-1"))
                .extracting(StoredMessage::id)
                .containsExactly(request.id());
    }

    @Test
    @DisplayName("a topic message is captured once, with no receiver")
    void topicMessageIsCapturedOnce() {
        var broadcast = Message.builder()
                .topic("task.process").senderId("coordinator").content("for whoever").build();

        sender.getMessageDispatcher().publish(broadcast).join();
        awaitUntil(() -> worker.received.size() == 1);
        awaitUntil(() -> sniffer.getHistory().findById(broadcast.id()).isPresent());

        StoredMessage stored = sniffer.getHistory().findById(broadcast.id()).orElseThrow();
        assertThat(stored.receiverId()).isNull();
        assertThat(sniffer.getHistory().findByFilter(m -> m.id().equals(broadcast.id()))).hasSize(1);
    }

    @Test
    @DisplayName("ScenarioRunner on node 2 sees a message sent from node 1")
    void scenarioRunnerCapturesOnRedis() {
        var runner = new ScenarioRunner(receiver);
        try {
            var scenario = new ScenarioBuilder("redis-capture")
                    .timeout(TIMEOUT)
                    .execute(rt -> {
                        sender.getMessageDispatcher().sendTo(Message.builder()
                                .topic("task.process").senderId("coordinator").receiverId("worker")
                                .content("scenario work").build()).join();
                        awaitUntil(() -> worker.received.size() == 1);
                    })
                    .verify(ctx -> List.of(ctx.assertMessageReceived("task.process")))
                    .build();

            EvaluationResult result = runner.run(scenario);

            assertThat(result.passed()).as("%s", result).isTrue();
        } finally {
            runner.shutdown();
        }
    }

    private JsonNode awaitMessagesListed(String... ids) throws Exception {
        var client = HttpClient.newHttpClient();
        var mapper = new ObjectMapper();
        var deadline = Instant.now().plus(TIMEOUT);
        JsonNode messages = null;
        while (Instant.now().isBefore(deadline)) {
            var response = client.send(
                    HttpRequest.newBuilder(URI.create(console.getBaseUrl() + "/api/messages")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            JsonNode body = mapper.readTree(response.body());
            messages = body.has("data") ? body.get("data") : body;
            JsonNode listed = messages;
            if (java.util.Arrays.stream(ids).allMatch(id -> find(listed, id).isPresent())) {
                return messages;
            }
            sleep();
        }
        throw new AssertionError("console never listed " + List.of(ids) + "; last answer: " + messages);
    }

    private static Optional<JsonNode> find(JsonNode messages, String id) {
        for (JsonNode node : messages) {
            if (id.equals(node.path("id").asText())) {
                return Optional.of(node);
            }
        }
        return Optional.empty();
    }

    private void awaitUntil(BooleanSupplier condition) {
        var deadline = Instant.now().plus(TIMEOUT);
        while (Instant.now().isBefore(deadline)) {
            if (condition.getAsBoolean()) {
                return;
            }
            sleep();
        }
        throw new AssertionError("condition never became true within " + TIMEOUT);
    }

    private void awaitResolvable(String agentId) {
        var deadline = Instant.now().plus(TIMEOUT);
        while (Instant.now().isBefore(deadline)) {
            var found = sender.getAgentDirectory().resolveEndpoint(agentId).join();
            if (found.isPresent() && !found.get().nodeId().isBlank()) {
                return;
            }
            sleep();
        }
        throw new AssertionError("Agent '" + agentId + "' never became resolvable");
    }

    private static int freePort() throws Exception {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void sleep() {
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting", e);
        }
    }

    static class WorkerAgent extends BaseAgent {

        final DialogueCapability dialogue = new DialogueCapability(this);
        final List<String> received = new CopyOnWriteArrayList<>();

        WorkerAgent() {
            super("worker", "Worker");
        }

        @AgenorMessageHandler("task.process")
        public void handleTask(Message message) {
            received.add(message.id());
        }

        @DialogueHandler(performatives = Performative.REQUEST)
        public void handleRequest(DialogueMessage message) {
            received.add(message.id());
        }
    }
}
