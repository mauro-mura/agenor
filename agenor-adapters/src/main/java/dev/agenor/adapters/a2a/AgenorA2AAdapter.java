package dev.agenor.adapters.a2a;

import dev.agenor.core.AgentDescriptor;
import dev.agenor.core.AgentEndpoint;
import dev.agenor.core.AgentStatus;
import dev.agenor.core.directory.AgentDirectory;
import dev.agenor.core.messaging.LocalEndpointProvider;
import dev.agenor.core.messaging.MessageDispatcher;
import dev.agenor.core.dialogue.DialogueMessage;
import dev.agenor.core.dialogue.Performative;
import io.a2a.spec.AgentCard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Main A2A adapter coordinating internal and external agent communication.
 *
 * <p>Features:
 * <ul>
 *   <li>Auto-routing: internal agents via MessageDispatcher, external via A2A HTTP</li>
 *   <li>Agent card caching for external agents</li>
 *   <li>Streaming support for long-running tasks</li>
 * </ul>
 *
 * <p>Usage:
 * <pre>{@code
 * // Create adapter
 * var adapter = new AgenorA2AAdapter(
 *     messageDispatcher,
 *     agentDirectory,
 *     "my-agent",
 *     Duration.ofMinutes(5)
 * );
 *
 * // Send to internal agent (auto-detected)
 * adapter.send(DialogueMessage.builder()
 *     .receiverId("internal-agent")
 *     .performative(Performative.REQUEST)
 *     .content(data)
 *     .build());
 *
 * // Send to external A2A agent (URL)
 * adapter.send(DialogueMessage.builder()
 *     .receiverId("https://external-agent.com")
 *     .performative(Performative.QUERY)
 *     .content("question")
 *     .build());
 * }</pre>
 *
 * @since 0.5.0
 */
public class AgenorA2AAdapter {

    private static final Logger log = LoggerFactory.getLogger(AgenorA2AAdapter.class);

    private final MessageDispatcher messageDispatcher;
    private final AgentDirectory agentDirectory;
    private final AgenorA2AClient externalClient;
    private final String localAgentId;
    private final Duration timeout;

    // Cache for external agent cards
    private final Map<String, CachedAgentCard> agentCardCache = new ConcurrentHashMap<>();
    private final Duration cacheExpiry = Duration.ofMinutes(10);

    public AgenorA2AAdapter(
            MessageDispatcher messageDispatcher,
            AgentDirectory agentDirectory,
            String localAgentId,
            Duration timeout) {
        this.messageDispatcher = messageDispatcher;
        this.agentDirectory = agentDirectory;
        this.externalClient = new AgenorA2AClient(timeout);
        this.localAgentId = localAgentId;
        this.timeout = timeout;
    }

    /**
     * Sends a message, auto-routing to internal or external agent.
     *
     * <p><b>Reply semantics</b>: the returned future resolves on the final outcome of the
     * exchange. An intermediate {@code AGREE} in a two-phase REQUEST exchange does not
     * resolve the future; resolution waits for the subsequent {@code INFORM}/{@code FAILURE}
     * (or an immediate {@code REFUSE}). See ADR-026.
     *
     * @param message the DialogueMessage to send
     * @return future that completes with the final reply received within the configured timeout
     */
    public CompletableFuture<DialogueMessage> send(DialogueMessage message) {
        String targetId = message.receiverId();

        // Check if internal agent
        if (isInternalAgent(targetId)) {
            log.debug("Routing to internal agent: {}", targetId);
            return sendInternal(message);
        }

        // Check if external A2A agent (URL format)
        if (isExternalA2AUrl(targetId)) {
            log.debug("Routing to external A2A agent: {}", targetId);
            return sendExternal(targetId, message);
        }

        // Unknown target
        return CompletableFuture.failedFuture(
            new IllegalArgumentException("Unknown agent: " + targetId +
                ". Must be registered internally or be an A2A URL (http/https)")
        );
    }

    /**
     * Sends a message to an internal agent via MessageDispatcher.
     *
     * <p>Registers a temporary {@code subscribeRecipient} for the sender ID, sends the
     * message, and resolves on the final reply delivered to that subscription. An
     * intermediate {@code AGREE} is observed but does not resolve the future; the
     * subscription stays open until a non-{@code AGREE} reply (typically {@code INFORM},
     * {@code FAILURE}, or an immediate {@code REFUSE}) arrives. See ADR-026.
     *
     * <p>On a networked dispatcher (a {@link LocalEndpointProvider}) the target's node finds the
     * reply recipient only through the directory. If the directory does not know it, the
     * recipient is registered at this node's endpoint before the message is sent and unregistered
     * when the call ends. A recipient the directory already knows is left as it is.
     */
    public CompletableFuture<DialogueMessage> sendInternal(DialogueMessage message) {
        CompletableFuture<DialogueMessage> replyFuture = new CompletableFuture<>();
        String replyTo = message.senderId() != null ? message.senderId() : localAgentId;
        var subscription = messageDispatcher.subscribeRecipient(replyTo, msg -> {
            var reply = DialogueMessage.fromMessage(msg);
            if (reply.performative() != Performative.AGREE) {
                replyFuture.complete(reply);
            }
            return CompletableFuture.completedFuture(null);
        });
        // A request carries the end of this wait, so its receiver does not run it after the
        // caller has been told it timed out (DialogueMessage.DEADLINE_HEADER).
        Instant deadline = opensAnExchange(message.performative())
                ? Instant.now().plus(timeout) : null;
        CompletableFuture<Boolean> registered = registerIfUnknown(replyTo);
        registered
                .thenCompose(ignored -> messageDispatcher.sendTo(message.toMessage(deadline)))
                .whenComplete((ignored, ex) -> {
                    if (ex != null) {
                        replyFuture.completeExceptionally(
                                ex instanceof CompletionException && ex.getCause() != null ? ex.getCause() : ex);
                    }
                });
        return replyFuture
                .orTimeout(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)
                .whenComplete((r, ex) -> {
                    subscription.unsubscribe();
                    registered.thenAccept(did -> {
                        if (did) {
                            unregister(replyTo);
                        }
                    });
                });
    }

    /**
     * Registers {@code recipientId} at this node's endpoint when replies may come from another
     * node and the directory does not know it.
     *
     * @return whether it was registered, and so has to be unregistered
     */
    private static boolean opensAnExchange(Performative performative) {
        return performative == Performative.REQUEST
                || performative == Performative.QUERY
                || performative == Performative.CFP;
    }

    private CompletableFuture<Boolean> registerIfUnknown(String recipientId) {
        if (!(messageDispatcher instanceof LocalEndpointProvider provider)) {
            return CompletableFuture.completedFuture(false);
        }
        Optional<AgentEndpoint> endpoint = provider.localEndpoint();
        if (endpoint.isEmpty()) {
            return CompletableFuture.completedFuture(false);
        }
        return agentDirectory.findById(recipientId).thenCompose(found -> found.isPresent()
                ? CompletableFuture.completedFuture(false)
                : agentDirectory.register(AgentDescriptor.builder(recipientId)
                                .agentName("A2A reply recipient " + recipientId)
                                .agentType("a2a-client")
                                .status(AgentStatus.RUNNING)
                                .endpoint(endpoint.get())
                                .build())
                        .thenApply(ignored -> true));
    }

    private void unregister(String recipientId) {
        agentDirectory.unregister(recipientId).whenComplete((ignored, ex) -> {
            if (ex != null) {
                log.warn("Could not unregister A2A reply recipient '{}' from the directory: {}",
                        recipientId, ex.getMessage());
            }
        });
    }

    /**
     * Sends a message to an external A2A agent.
     */
    public CompletableFuture<DialogueMessage> sendExternal(String agentUrl, DialogueMessage message) {
        return externalClient.send(agentUrl, message, localAgentId);
    }

    /**
     * Sends with streaming for long-running tasks.
     */
    public CompletableFuture<DialogueMessage> sendWithStreaming(
            DialogueMessage message,
            AgenorA2AClient.StatusCallback statusCallback) {

        String targetId = message.receiverId();

        if (!isExternalA2AUrl(targetId)) {
            // Internal agents don't support streaming in this version
            return send(message);
        }

        return externalClient.sendWithStreaming(targetId, message, localAgentId, statusCallback);
    }

    /**
     * Gets the AgentCard for an external A2A agent (cached).
     */
    public CompletableFuture<AgentCard> getExternalAgentCard(String agentUrl) {
        CachedAgentCard cached = agentCardCache.get(agentUrl);

        if (cached != null && !cached.isExpired()) {
            return CompletableFuture.completedFuture(cached.card());
        }

        return externalClient.getAgentCard(agentUrl)
            .thenApply(card -> {
                agentCardCache.put(agentUrl, new CachedAgentCard(card, System.currentTimeMillis()));
                return card;
            });
    }

    /**
     * Checks if a target is an internal agent.
     */
    public boolean isInternalAgent(String targetId) {
        if (targetId == null) return false;
        return agentDirectory.findById(targetId).join().isPresent();
    }

    /**
     * Checks if a target is an external A2A URL.
     */
    public boolean isExternalA2AUrl(String targetId) {
        if (targetId == null) return false;
        return targetId.startsWith("http://") || targetId.startsWith("https://");
    }

    /**
     * Validates connectivity to an external A2A agent.
     */
    public CompletableFuture<Boolean> validateExternalAgent(String agentUrl) {
        return externalClient.isA2AAgent(agentUrl);
    }

    /**
     * Clears the agent card cache.
     */
    public void clearCache() {
        agentCardCache.clear();
    }

    /**
     * Gets the local agent ID.
     */
    public String getLocalAgentId() {
        return localAgentId;
    }

    /**
     * Gets the underlying A2A client.
     */
    public AgenorA2AClient getExternalClient() {
        return externalClient;
    }

    // Cache entry
    private record CachedAgentCard(AgentCard card, long cachedAt) {
        boolean isExpired() {
            return System.currentTimeMillis() - cachedAt > Duration.ofMinutes(10).toMillis();
        }
    }
}
