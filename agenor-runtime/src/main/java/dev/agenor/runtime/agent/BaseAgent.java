package dev.agenor.runtime.agent;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.IntStream;

import dev.agenor.core.context.AgentContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import dev.agenor.core.Agent;
import dev.agenor.core.AgentDescriptor;
import dev.agenor.core.directory.AgentDirectory;
import dev.agenor.core.AgentStatus;
import dev.agenor.core.Behavior;
import dev.agenor.core.BehaviorScheduler;
import dev.agenor.core.LifecycleHooks;
import dev.agenor.core.Message;
import dev.agenor.core.MessageHandler;
import dev.agenor.core.mailbox.AgentMailbox;
import dev.agenor.core.deadletter.DeadLetterQueue;
import dev.agenor.core.telemetry.AgenorTelemetry;
import dev.agenor.core.mailbox.MailboxConfig;
import dev.agenor.core.messaging.MessageDispatcher;
import dev.agenor.core.memory.MemoryEntry;
import dev.agenor.core.memory.MemoryException;
import dev.agenor.core.memory.MemoryQuery;
import dev.agenor.core.memory.MemoryScope;
import dev.agenor.core.memory.MemoryStats;
import dev.agenor.core.memory.MemoryStore;
import dev.agenor.runtime.behavior.BaseBehavior;
import dev.agenor.runtime.mailbox.DefaultAgentMailbox;

/**
 * Base implementation for all agents in the Agenor framework.
 *
 * <p>Provides core functionality including:
 * <ul>
 *   <li>Lifecycle management (start/stop)</li>
 *   <li>Message handling</li>
 *   <li>Behavior scheduling</li>
 *   <li>Agent directory integration</li>
 *   <li>Memory management (since 0.6.0)</li>
 * </ul>
 *
 * <p>All concrete agents should extend this class and implement
 * the required lifecycle methods.
 *
 * <p><b>Memory Support (since 0.6.0):</b>
 * Agents can optionally use memory features by calling memory methods.
 * Memory features are only available if {@link #setMemoryStore(MemoryStore)}
 * is called during initialization.
 *
 * <p>Example usage:
 * <pre>{@code
 * @Agent("my-agent")
 * public class MyAgent extends BaseAgent {
 *
 *     @Override
 *     protected void onStart() {
 *         // Use memory if available
 *         rememberShort("session-id", "abc123", Duration.ofMinutes(30));
 *         rememberLong("user-preference", "dark-mode");
 *     }
 *
 *     @AgenorMessageHandler("process-request")
 *     public void handleRequest(Message message) {
 *         recall("session-id", MemoryScope.SHORT_TERM)
 *             .thenAccept(sessionId -> {
 *                 log.info("Processing for session: {}", sessionId);
 *             });
 *     }
 * }
 * }</pre>
 *
 * @since 0.1.0
 */
public abstract class BaseAgent implements Agent, LifecycleHooks {

    /** Locks for {@link #shareMemory}, shared by every agent of the process; see {@link #shareLock}. */
    private static final ReentrantLock[] SHARE_LOCKS = IntStream.range(0, 64)
        .mapToObj(i -> new ReentrantLock())
        .toArray(ReentrantLock[]::new);

    /** Runs {@link #shareMemory}, which waits for its lock and for the store, on a virtual thread. */
    private static final Executor SHARE_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    protected final Logger log = LoggerFactory.getLogger(getClass());

    private final String agentId;
    private final String agentName;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<String, Behavior> behaviors = new ConcurrentHashMap<>();
    private volatile AgentStatus currentStatus = AgentStatus.STOPPED;

    private dev.agenor.core.messaging.Subscription directMessageSubscription;
    private volatile AgentMailbox mailbox;
    private final Map<String, List<MessageHandler>> directTopicHandlers = new ConcurrentHashMap<>();
    private final List<dev.agenor.core.messaging.Subscription> topicSubscriptions =
            new CopyOnWriteArrayList<>();

    // Lifecycle hooks - thread-safe collections
    private final List<Runnable> startHooks = new CopyOnWriteArrayList<>();
    private final List<Runnable> stopHooks = new CopyOnWriteArrayList<>();

    // Core services (injected by runtime)
    protected BehaviorScheduler behaviorScheduler;
    private volatile AgenorTelemetry telemetry = AgenorTelemetry.noop();
    private volatile DeadLetterQueue deadLetterQueue = DeadLetterQueue.noop();
    protected AgentDirectory agentDirectory;

    // Memory support (injected by runtime, optional - since 0.6.0)
    protected MemoryStore memoryStore;
    private String memoryNamespace;

    protected AgentDescriptor agentDescriptor;

    /**
     * Create an agent identified by its {@link dev.agenor.core.annotations.Agent @Agent}
     * annotation, falling back to a random UUID when the class does not declare an id.
     *
     * <p>Until 0.34.0 this constructor always generated a UUID and never read the annotation,
     * so {@code @Agent("hello-agent")} on a manually registered agent had no effect on its
     * identity — the id it is addressed by, published under and listed as in the directory.
     * Every example in this repository worked around it by repeating the id in a
     * {@code super(...)} call, which reads like a convention and was a workaround.
     *
     * <p>An explicit id still wins: {@link #BaseAgent(String)} and its siblings do not consult
     * the annotation, because an agent class instantiated more than once needs per-instance ids
     * and only the subclass knows that. A class annotated with a fixed id and instantiated twice
     * produces two agents claiming one address — that is the annotation being taken at its word,
     * not a defect here.
     *
     * <p>The annotation is not {@code @Inherited}, so a subclass of an annotated agent declares
     * its own or gets a UUID.
     */
    protected BaseAgent() {
        // Resolved in the body, not passed to this(...): a constructor's delegation arguments
        // may not touch `this`, and only the runtime class knows which @Agent applies.
        // getClass() is legal here — Object's constructor has already run.
        var declared = declaredAgentId(getClass());
        var id = declared != null ? declared : UUID.randomUUID().toString();
        this.agentId = id;
        this.agentName = id;
        this.agentDescriptor = createDefaultDescriptor();
        this.memoryNamespace = "agent:" + id + ":";
    }

    /**
     * Create agent with specific ID
     */
    protected BaseAgent(String agentId) {
        this(agentId, agentId);
    }

    /**
     * Create an agent with ID and name
     * @param agentId the agent identifier
     * @param agentName the agent display name
     */
    protected BaseAgent(String agentId, String agentName) {
        this.agentId = agentId;
        this.agentName = agentName;

        this.agentDescriptor = createDefaultDescriptor();
        this.memoryNamespace = "agent:" + agentId + ":";
    }

    /**
     * Create an agent with a specific ID, receiving all core services via {@link AgentContext}.
     *
     * <p>Convenience for subclasses that want to accept an {@code AgentContext}
     * in their own constructor and propagate it upward:
     *
     * <pre>{@code
     * public class MyAgent extends BaseAgent {
     *     public MyAgent(AgentContext ctx) {
     *         super("my-agent", ctx);
     *     }
     * }
     * }</pre>
     *
     * @param agentId the agent identifier
     * @param ctx     the aggregated core services, not null
     * @since 0.10.0
     */
    protected BaseAgent(String agentId, AgentContext ctx) {
        this(agentId, agentId, ctx);
    }

    /**
     * Create an agent with ID, name, and all core services via {@link AgentContext}.
     *
     * @param agentId   the agent identifier
     * @param agentName the agent display name
     * @param ctx       the aggregated core services, not null
     * @since 0.10.0
     */
    protected BaseAgent(String agentId, String agentName, AgentContext ctx) {
        this.agentId = agentId;
        this.agentName = agentName;
        this.agentDescriptor = createDefaultDescriptor();
        this.memoryNamespace = "agent:" + agentId + ":";

        // Pre-wire services from context; AgentFactory setter-injection is still
        // called for BaseAgent subclasses and will be a no-op (overwrite with same refs).
        this.messageDispatcher = ctx.messageDispatcher();
        this.agentDirectory = ctx.agentDirectory();
        this.behaviorScheduler = ctx.behaviorScheduler();
        this.memoryStore = ctx.memoryStore();
    }

    /**
     * The id declared by {@code @Agent(value = ...)} on {@code type}, or {@code null} when the
     * class is not annotated or leaves the value empty.
     *
     * @since 0.34.0
     */
    private static String declaredAgentId(Class<?> type) {
        var annotation = type.getAnnotation(dev.agenor.core.annotations.Agent.class);
        if (annotation == null || annotation.value().isBlank()) {
            return null;
        }
        return annotation.value().trim();
    }

    @Override
    public String getAgentId() {
        return agentId;
    }

    @Override
    public String getAgentName() {
        return agentName;
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    @Override
    public CompletableFuture<Void> start() {
        if (running.compareAndSet(false, true)) {
            log.info("Starting agent: {} ({})", agentName, agentId);
            currentStatus = AgentStatus.STARTING;

            return CompletableFuture.runAsync(() -> {
                try {
                    // Initialize services if not already set
                    initializeServices();

                    // Auto-Subscribe to direct messages
                    autoSubscribeDirectMessages();

                    // Register with directory
                    registerWithDirectory();

                    // Start behaviors
                    startBehaviors();

                    // Call lifecycle hook
                    onStart();

                    // Execute registered start hooks (e.g., for persistence)
                    executeStartHooks();

                    // Only now does the mailbox route what it has queued: see openMailbox()
                    openMailbox();

                    currentStatus = AgentStatus.RUNNING;
                    log.info("Agent started successfully: {} ({})", agentName, agentId);

                } catch (Exception e) {
                    currentStatus = AgentStatus.ERROR;
                    running.set(false);
                    // A mailbox that was never opened would hold what it queued forever, and a
                    // transport waiting on those outcomes with it: give them back unacknowledged.
                    unsubscribeDirectMessages();
                    log.error("Failed to start agent: {}", agentId, e);
                    throw new RuntimeException("Failed to start agent: " + agentId, e);
                }
            });
        }

        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> stop() {
        if (running.compareAndSet(true, false)) {
            log.info("Stopping agent: {} ({})", agentName, agentId);
            currentStatus = AgentStatus.STOPPING;

            return CompletableFuture.runAsync(() -> {
                try {
                    // Close the inbound path FIRST: take no new message, and wait for the
                    // handlers already running. Only then do the stop hooks run, so a handler
                    // still finds the DialogueCapability it replies through — which shuts down
                    // from a stop hook — and a persistence hook saves state those handlers have
                    // finished changing. The reverse order discarded the reply of every dialogue
                    // handler in flight at an orderly stop, and on Redis left its entry pending.
                    unsubscribeDirectMessages();

                    // Execute registered stop hooks (e.g., dialogue, persistence)
                    executeStopHooks();

                    // Call lifecycle hook
                    onStop();

                    // Stop behaviors
                    stopBehaviors();

                    // Unregister from directory
                    unregisterFromDirectory();

                    currentStatus = AgentStatus.STOPPED;
                    log.info("Agent stopped successfully: {} ({})", agentName, agentId);

                } catch (Exception e) {
                    currentStatus = AgentStatus.ERROR;
                    log.error("Error stopping agent: " + agentId, e);
                }
            });
        }

        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void addBehavior(Behavior behavior) {
        behaviors.put(behavior.getBehaviorId(), behavior);
        if (running.get() && behaviorScheduler != null) {
            behaviorScheduler.schedule(behavior);
        }
    }

    @Override
    public void removeBehavior(String behaviorId) {
        Behavior behavior = behaviors.remove(behaviorId);
        if (behavior != null) {
            behavior.stop();
            if (behaviorScheduler != null) {
                behaviorScheduler.cancel(behaviorId);
            }
        }
    }

    /**
     * Returns a snapshot of all behaviors currently registered on this agent.
     *
     * <p>The returned list is a point-in-time copy; modifications to it do not
     * affect the agent's behavior collection. Used by
     * {@code HitlAnnotationProcessor} during agent registration.
     *
     * @return immutable snapshot of registered behaviors
     * @since 0.13.0
     */
    public List<Behavior> getBehaviors() {
        return List.copyOf(behaviors.values());
    }


    private MessageDispatcher messageDispatcher;

    public void setMessageDispatcher(MessageDispatcher dispatcher) {
        this.messageDispatcher = dispatcher;
    }

    /**
     * Returns the message dispatcher for this agent.
     *
     * @since 0.20.0
     */
    @Override
    public MessageDispatcher getMessageDispatcher() {
        return messageDispatcher;
    }

    /**
     * Set the behavior scheduler for this agent
     */
    public void setBehaviorScheduler(BehaviorScheduler behaviorScheduler) {
        this.behaviorScheduler = behaviorScheduler;
    }

    /**
     * Sets the telemetry this agent's inbound path reports to.
     *
     * <p>Set by the runtime at registration, alongside the dispatcher and the directory. An
     * agent that is never registered keeps the no-op instance, so nothing here depends on
     * having a telemetry backend.
     *
     * @param telemetry the telemetry instance; {@code null} restores the no-op
     * @since 0.31.0
     */
    public void setTelemetry(AgenorTelemetry telemetry) {
        this.telemetry = telemetry != null ? telemetry : AgenorTelemetry.noop();
    }

    /**
     * @return the telemetry wired into this agent; never {@code null}
     * @since 0.31.0
     */
    public AgenorTelemetry getTelemetry() {
        return telemetry;
    }

    /**
     * Sets where this agent records a message it gives up on without handling it.
     *
     * <p>Set by the runtime at registration to its own dead-letter queue, the one
     * {@link dev.agenor.runtime.AgenorRuntime#getDeadLetterQueue()} returns, alongside the
     * dispatcher and the telemetry. Today the one such message
     * is a dialogue request whose deadline passed before it was delivered
     * ({@link dev.agenor.core.dialogue.DialogueMessage#DEADLINE_HEADER}). An agent that is never
     * registered keeps the no-op queue, and such a message leaves only a warning.
     *
     * @param deadLetterQueue the queue; {@code null} restores the no-op
     * @since 0.43.0
     */
    public void setDeadLetterQueue(DeadLetterQueue deadLetterQueue) {
        this.deadLetterQueue = deadLetterQueue != null ? deadLetterQueue : DeadLetterQueue.noop();
    }

    /**
     * @return the dead-letter queue wired into this agent; never {@code null}
     * @since 0.43.0
     */
    public DeadLetterQueue getDeadLetterQueue() {
        return deadLetterQueue;
    }

    /**
     * Get current agent status
     */
    public AgentStatus getStatus() {
        return currentStatus;
    }

    /**
     * Set the agent directory for this agent
     */
    public void setAgentDirectory(AgentDirectory agentDirectory) {
        this.agentDirectory = agentDirectory;
    }

    /**
     * Sets the descriptor this agent registers with.
     *
     * <p>{@code AgentFactory} and {@code AgenorRuntime.registerAgent} call it with the descriptor
     * they built for this agent; the runtime's carries the endpoint at which other nodes reach
     * it. {@link #start()} registers the agent again from this copy, so whatever it lacks is
     * erased from the directory.
     *
     * <p>An override that changes a field, such as capabilities known only at run time, should
     * derive the new descriptor from the one it receives. A descriptor built by hand has no
     * endpoint: on a networked transport the agent is then listed in the directory and cannot
     * be reached, with no error on either side.
     *
     * @param descriptor the descriptor to register with
     */
    public void setAgentDescriptor(AgentDescriptor descriptor) {
        this.agentDescriptor = descriptor;
        log.debug("Agent descriptor set: type={}, capabilities={}",
                 descriptor.agentType(), descriptor.capabilities());
    }

    /**
     * Injects the memory store (optional).
     * Called by the runtime during agent initialization.
     *
     * <p>If not set, memory operations will throw {@link IllegalStateException}.
     *
     * @param memoryStore the memory store
     * @since 0.6.0
     */
    public void setMemoryStore(MemoryStore memoryStore) {
        this.memoryStore = memoryStore;
        log.debug("Memory store configured for agent: {}", agentId);
    }

    // =========================================================================
    // LIFECYCLE HOOKS API
    // =========================================================================

    /**
     * Register a hook to be executed when the agent starts.
     * Hooks are executed AFTER onStart() is called.
     *
     * This is useful for external components (like PersistenceManager) to
     * perform actions during agent startup.
     *
     * @param hook the runnable to execute on start
     */
    @Override
    public void onStartHook(Runnable hook) {
        if (hook != null) {
            startHooks.add(hook);
            log.trace("Registered start hook for agent {}", agentId);
        }
    }

    /**
     * Register a hook to be executed when the agent stops.
     * Hooks are executed BEFORE onStop() is called.
     *
     * This is critical for persistence - it ensures state is saved
     * before the agent shuts down completely.
     *
     * @param hook the runnable to execute on stop
     */
    @Override
    public void onStopHook(Runnable hook) {
        if (hook != null) {
            stopHooks.add(hook);
            log.trace("Registered stop hook for agent {}", agentId);
        }
    }

    /**
     * Remove a previously registered start hook
     *
     * @param hook the hook to remove
     * @return true if the hook was found and removed
     */
    public boolean removeStartHook(Runnable hook) {
        return startHooks.remove(hook);
    }

    /**
     * Remove a previously registered stop hook
     *
     * @param hook the hook to remove
     * @return true if the hook was found and removed
     */
    public boolean removeStopHook(Runnable hook) {
        return stopHooks.remove(hook);
    }

    /**
     * Clear all registered start hooks
     */
    public void clearStartHooks() {
        startHooks.clear();
    }

    /**
     * Clear all registered stop hooks
     */
    public void clearStopHooks() {
        stopHooks.clear();
    }

    /**
     * Execute all registered start hooks
     */
    private void executeStartHooks() {
        if (startHooks.isEmpty()) {
            return;
        }

        log.debug("Executing {} start hooks for agent {}", startHooks.size(), agentId);

        for (Runnable hook : startHooks) {
            try {
                hook.run();
            } catch (Exception e) {
                log.error("Error executing start hook for agent {}", agentId, e);
                // Continue with other hooks even if one fails
            }
        }
    }

    /**
     * Execute all registered stop hooks
     */
    private void executeStopHooks() {
        if (stopHooks.isEmpty()) {
            return;
        }

        log.debug("Executing {} stop hooks for agent {}", stopHooks.size(), agentId);

        for (Runnable hook : stopHooks) {
            try {
                hook.run();
            } catch (Exception e) {
                log.error("Error executing stop hook for agent {}", agentId, e);
                // Continue with other hooks even if one fails
            }
        }
    }

    protected void initializeServices() {
    }

    /**
     * Lifecycle hook called when agent starts
     */
    protected void onStart() {
        // Override in subclasses
    }

    /**
     * Lifecycle hook called when agent stops
     */
    protected void onStop() {
        // Override in subclasses
    }

    /**
     * Opens this agent's inbound path: one mailbox, holding the agent's only persistent
     * recipient subscription.
     *
     * <p>Called during agent start, and deliberately <em>before</em> start hooks run, so
     * that a {@code DialogueCapability} registering from a start hook finds a mailbox to
     * join as a consumer instead of taking out a rival subscription of its own (ADR-032).
     *
     * <p>The mailbox subscribes here but is not started: it queues what arrives and routes
     * nothing until {@link #openMailbox()}, after the start hooks. See there for why.
     */
    private void autoSubscribeDirectMessages() {
        if (messageDispatcher == null) {
            log.warn("Agent '{}': Cannot auto-subscribe - no message dispatcher", agentId);
            return;
        }

        try {
            var box = createMailbox(MessageHandler.sync(this::handleDirectMessage));
            mailbox = box;

            // box::offer is handed over unwrapped on purpose: its future completes when the
            // handler completes, so a transport that acknowledges on completion acknowledges
            // after processing rather than at enqueue (ADR-033 D-1).
            directMessageSubscription = messageDispatcher.subscribeRecipient(
                    getAgentId(),
                    box::offer
            );

            log.debug("Agent '{}' auto-subscribed for direct messages", agentId);

        } catch (Exception e) {
            log.error("Failed to auto-subscribe direct messages for agent '{}': {}",
                    agentId, e.getMessage());
        }
    }

    /**
     * Starts routing what the mailbox has queued, once the agent's consumers are in place.
     *
     * <p>Routing chooses a lane per message, and the dialogue lane exists only once a
     * {@code DialogueCapability} has registered, which it does from a start hook. A mailbox
     * routing from the moment it subscribes sent dialogue traffic that arrived in between to
     * {@link #onDirectMessage}, whose default ignores it; the completed outcome then had the
     * transport acknowledge it, so the message was lost. On Redis that window is reachable: an
     * entry written while the node was down is delivered as soon as the node's consumer loop
     * starts, and a directory registration over JDBC was enough to lose that race every time.
     *
     * <p>The cost is that nothing addressed to this agent is handled while it starts. A start
     * hook or {@link #onStart()} must not wait for one of its own messages to be handled: on
     * Redis, a {@code sendTo} to an agent on the same node completes only when the handler does.
     */
    private void openMailbox() {
        var box = mailbox;
        if (box != null) {
            box.start();
        }
    }

    /**
     * Creates this agent's mailbox.
     *
     * <p>The one place the runtime's own implementation is named. Override to hand the agent a
     * different {@link AgentMailbox} — an instrumented one, or a different queueing strategy —
     * without touching how the inbound path is wired. Called once, when the agent starts.
     *
     * @param pushConsumer receives every message the mailbox does not route to a dialogue
     *                     consumer; must be passed to the mailbox unchanged
     * @return a non-null mailbox, not yet started
     * @since 0.27.0
     */
    protected AgentMailbox createMailbox(MessageHandler pushConsumer) {
        return new DefaultAgentMailbox(getAgentId(), mailboxConfig(), pushConsumer, getTelemetry());
    }

    /**
     * Returns the bounds and overflow behaviour for this agent's mailbox.
     *
     * <p>Override to give one agent a different capacity or overflow policy. Read once, when
     * the agent starts.
     *
     * @return a non-null configuration; {@link MailboxConfig#defaults()} unless overridden
     */
    protected MailboxConfig mailboxConfig() {
        return MailboxConfig.defaults();
    }

    /**
     * Returns this agent's mailbox, the owner of its inbound path.
     *
     * <p>Present only while the agent is started and a message dispatcher is set. Intended
     * for components that consume the agent's inbound traffic, such as the dialogue layer.
     *
     * @return the mailbox, or an empty optional if the agent is not started
     * @since 0.27.0
     */
    public java.util.Optional<AgentMailbox> mailbox() {
        return java.util.Optional.ofNullable(mailbox);
    }

    /**
     * Unsubscribe from direct messages during agent shutdown.
     */
    /**
     * Releases the topic subscriptions created for this agent's {@code @AgenorMessageHandler}
     * methods. One failing subscription must not keep the others alive, so each is cancelled
     * independently.
     */
    private void unsubscribeAnnotationTopics() {
        for (var subscription : topicSubscriptions) {
            try {
                subscription.unsubscribe();
            } catch (Exception e) {
                log.error("Error unsubscribing topic subscription {} for agent '{}': {}",
                        subscription.subscriptionId(), agentId, e.getMessage());
            }
        }
        if (!topicSubscriptions.isEmpty()) {
            log.debug("Agent '{}' released {} annotation topic subscription(s)",
                    agentId, topicSubscriptions.size());
            topicSubscriptions.clear();
        }
        directTopicHandlers.clear();
    }

    private void unsubscribeDirectMessages() {
        unsubscribeAnnotationTopics();
        if (directMessageSubscription != null) {
            try {
                directMessageSubscription.unsubscribe();
                directMessageSubscription = null;
                log.debug("Agent '{}' unsubscribed from direct messages", agentId);
            } catch (Exception e) {
                log.error("Error unsubscribing direct messages for agent '{}': {}",
                        agentId, e.getMessage());
            }
        }
        // Closed after the subscription, and after stop hooks have already run, so nothing
        // is still being offered to a mailbox whose drain is going away.
        var box = mailbox;
        if (box != null) {
            mailbox = null;
            box.stop();
        }
    }

    /**
     * Registers a handler to be invoked for direct (point-to-point) messages whose
     * {@link Message#topic()} matches the given topic.
     *
     * <p>Used internally by the runtime's annotation processor so that
     * {@code @AgenorMessageHandler}-annotated methods also fire for messages sent
     * via {@code sendTo()}/{@code receiverId} addressing, not just topic pub/sub.
     *
     * @param topic   the exact topic to match against {@link Message#topic()}
     * @param handler the handler to invoke on a match
     * @since 0.25.0
     */
    public void registerDirectTopicHandler(String topic, MessageHandler handler) {
        Objects.requireNonNull(topic, "topic");
        Objects.requireNonNull(handler, "handler");
        directTopicHandlers.computeIfAbsent(topic, k -> new CopyOnWriteArrayList<>()).add(handler);
    }

    /**
     * Hands this agent the topic subscription created for one of its
     * {@code @AgenorMessageHandler} methods, so that stopping the agent releases it.
     *
     * <p>Used internally by the runtime's annotation processor. Without it the
     * {@link dev.agenor.core.messaging.Subscription} has no owner and nothing can ever
     * cancel it: the subscription outlives the agent for the life of the process.
     *
     * @param subscription the subscription to release when this agent stops
     * @since 0.29.0
     */
    public void registerTopicSubscription(dev.agenor.core.messaging.Subscription subscription) {
        Objects.requireNonNull(subscription, "subscription");
        topicSubscriptions.add(subscription);
    }

    /**
     * Handle direct messages received by this agent.
     * Override to customize handling, or use @AgenorMessageHandler annotations.
     */
    protected void handleDirectMessage(Message message) {
        log.trace("Agent '{}' received direct message from '{}': {}",
                agentId, message.senderId(), message.content());

        List<MessageHandler> handlers = message.topic() == null ? null : directTopicHandlers.get(message.topic());
        if (handlers != null && !handlers.isEmpty()) {
            // Every handler runs even when an earlier one fails, but a failure is not
            // swallowed: it is rethrown so the mailbox can fail this message's outcome and the
            // transport can decline to acknowledge it (ADR-033 D-5). Logging and returning
            // normally, as this did before, was the second place the delivery chain ended.
            RuntimeException failure = null;
            for (var handler : handlers) {
                try {
                    handler.handle(message).join();
                } catch (Exception e) {
                    log.error("Error executing @AgenorMessageHandler for topic '{}' on direct message to '{}': {}",
                            message.topic(), agentId, e.getMessage(), e);
                    if (failure == null) {
                        failure = new IllegalStateException(
                                "@AgenorMessageHandler failed for topic '" + message.topic()
                                        + "' on agent '" + agentId + "'", e);
                    } else {
                        failure.addSuppressed(e);
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
            return;
        }

        // Delegate to user hook
        onDirectMessage(message);
    }

    /**
     * Called when agent receives a direct message.
     * Override to handle direct messages in a centralized way.
     *
     * Note: This is only called if no @AgenorMessageHandler matches.
     *
     * @param message the received message
     */
    protected void onDirectMessage(Message message) {
        // Default: log and ignore
        log.trace("Agent '{}' received unhandled direct message from '{}': {}",
                agentId, message.senderId(), message.content());
    }

    /**
     * Send a direct message to another agent (fire-and-forget).
     *
     * @param receiverAgentId the target agent ID
     * @param content the message content
     * @return CompletableFuture that completes when sent
     */
    protected CompletableFuture<Void> sendTo(String receiverAgentId, Object content) {
        Message message = Message.builder()
                .senderId(agentId)
                .receiverId(receiverAgentId)
                .content(content)
                .build();

        log.trace("Agent '{}' sending to '{}': {}", agentId, receiverAgentId, content);

        return messageDispatcher.sendTo(message);
    }

    /**
     * Reply to a received message.
     * Automatically sets correlation ID and receiver.
     *
     * @param originalMessage the message to reply to
     * @param content the reply content
     * @return CompletableFuture that completes when reply is sent
     */
    protected CompletableFuture<Void> replyTo(Message originalMessage, Object content) {
        Message reply = originalMessage.reply(content)
                .senderId(agentId)
                .build();

        log.trace("Agent '{}' replying to message {} from '{}'",
                agentId, originalMessage.id(), originalMessage.senderId());

        return messageDispatcher.sendTo(reply);
    }

    private void startBehaviors() {
        if (behaviorScheduler != null) {
            behaviors.values().forEach(behavior -> {
                // Reactivate behavior if it was stopped (e.g., after agent restart)
                if (behavior instanceof BaseBehavior baseBehavior) {
                    baseBehavior.activate();
                }
                behaviorScheduler.schedule(behavior);
            });
        }
    }

    private void stopBehaviors() {
        behaviors.values().forEach(Behavior::stop);
    }

    /**
     * Re-registers this agent as RUNNING, carrying over every field of the descriptor the
     * runtime handed us.
     *
     * <p>This overwrites the row written at {@code registerAgent} time, so anything omitted here
     * is silently erased on start. The endpoint is the field that hurts most: it names the node a
     * peer must route to, and a directory row whose {@code node_id} is blank sends cross-node
     * messages to a stream nobody reads — with no error on either side. See
     * {@code LocalEndpointProvider} and ADR-028.
     */
    private void registerWithDirectory() {
        if (agentDirectory != null) {
            var descriptor = AgentDescriptor.builder(agentDescriptor.agentId())
                    .agentName(agentDescriptor.agentName())
                    .agentType(agentDescriptor.agentType())  // From annotation
                    .capabilities(agentDescriptor.capabilities())  // From annotation
                    .metadata(agentDescriptor.metadata())  // From annotation
                    .status(AgentStatus.RUNNING)  // Update current status
                    .endpoint(agentDescriptor.endpoint())  // How peers reach this node
                    .registeredAt(agentDescriptor.registeredAt())
                    .build();

            agentDirectory.register(descriptor).join();
        }
    }

    private void unregisterFromDirectory() {
        if (agentDirectory != null) {
            agentDirectory.unregister(agentId).join();
        }
    }

// ========== MEMORY API (since 0.6.0) ==========

    /**
     * Stores a short-term memory (volatile, cleared on restart).
     *
     * <p>Short-term memories are suitable for:
     * <ul>
     *   <li>Temporary state during task execution</li>
     *   <li>Caching of computed values</li>
     *   <li>Session-specific information</li>
     * </ul>
     *
     * @param key the memory key (will be namespaced automatically)
     * @param content the memory content, not blank
     * @return a future that completes when stored
     * @throws IllegalStateException if memory store not configured
     * @throws NullPointerException if key is null
     * @throws IllegalArgumentException if key or content is blank; thrown by the call,
     *         before the store sees the entry
     * @since 0.6.0
     */
    protected CompletableFuture<Void> rememberShort(String key, String content) {
        return rememberShort(key, content, null);
    }

    /**
     * Stores a short-term memory with expiration.
     *
     * @param key the memory key (will be namespaced automatically)
     * @param content the memory content, not blank
     * @param ttl time-to-live (null = never expires)
     * @return a future that completes when stored
     * @throws IllegalStateException if memory store not configured
     * @throws NullPointerException if key is null
     * @throws IllegalArgumentException if key or content is blank; thrown by the call,
     *         before the store sees the entry
     * @since 0.6.0
     */
    protected CompletableFuture<Void> rememberShort(String key, String content, Duration ttl) {
        ensureMemoryStore();
        requireKey(key);

        var entry = MemoryEntry.builder(content)
            .ownerId(agentId)
            .expiresAt(ttl != null ? java.time.Instant.now().plus(ttl) : null)
            .metadata("type", "agent-memory")
            .build();

        return memoryStore.store(namespaced(key), entry, MemoryScope.SHORT_TERM)
            .whenComplete((v, ex) -> {
                if (ex == null) {
                    log.trace("Stored short-term memory: key={}, ttl={}", key, ttl);
                } else {
                    log.error("Failed to store short-term memory: key={}", key, ex);
                }
            });
    }

    /**
     * Stores a long-term memory (persistent, survives restart).
     *
     * <p>Long-term memories are suitable for:
     * <ul>
     *   <li>Learned facts and knowledge</li>
     *   <li>User preferences</li>
     *   <li>Historical patterns</li>
     * </ul>
     *
     * @param key the memory key (will be namespaced automatically)
     * @param content the memory content, not blank
     * @return a future that completes when stored
     * @throws IllegalStateException if memory store not configured
     * @throws NullPointerException if key is null
     * @throws IllegalArgumentException if key or content is blank; thrown by the call,
     *         before the store sees the entry
     * @since 0.6.0
     */
    protected CompletableFuture<Void> rememberLong(String key, String content) {
        ensureMemoryStore();
        requireKey(key);

        var entry = MemoryEntry.builder(content)
            .ownerId(agentId)
            .metadata("type", "agent-memory")
            .metadata("stored_at", java.time.Instant.now().toString())
            .build();

        return memoryStore.store(namespaced(key), entry, MemoryScope.LONG_TERM)
            .whenComplete((v, ex) -> {
                if (ex == null) {
                    log.trace("Stored long-term memory: key={}", key);
                } else {
                    log.error("Failed to store long-term memory: key={}", key, ex);
                }
            });
    }

    /**
     * Stores a long-term memory with metadata.
     *
     * @param key the memory key
     * @param content the memory content, not blank
     * @param metadata additional metadata
     * @return a future that completes when stored
     * @throws IllegalStateException if memory store not configured
     * @throws NullPointerException if key is null
     * @throws IllegalArgumentException if key or content is blank; thrown by the call,
     *         before the store sees the entry
     * @since 0.6.0
     */
    protected CompletableFuture<Void> rememberLong(String key, String content,
                                                    Map<String, Object> metadata) {
        ensureMemoryStore();
        requireKey(key);

        var builder = MemoryEntry.builder(content)
            .ownerId(agentId)
            .metadata("type", "agent-memory");

        metadata.forEach(builder::metadata);

        return memoryStore.store(namespaced(key), builder.build(), MemoryScope.LONG_TERM)
            .whenComplete((v, ex) -> {
                if (ex == null) {
                    log.trace("Stored long-term memory with metadata: key={}", key);
                } else {
                    log.error("Failed to store long-term memory: key={}", key, ex);
                }
            });
    }

    /**
     * Shares a memory with other agents (for coordination).
     *
     * <p>Shared memories allow multiple agents to access the same information,
     * useful for orchestrated workflows and multi-agent collaboration.
     *
     * <p>The key is shared by every agent on the store, so an entry is its owner's: if
     * {@code shared:<key>} already exists and another agent owns it, the future fails with
     * {@link MemoryException.ErrorType#ACCESS_DENIED} and the entry is left as it was. The owner
     * can replace its own entry.
     *
     * <p>The check and the write run under one lock per key, so two agents of this process that
     * share a new key at the same moment cannot both win: one stores, the other is refused. The
     * lock lives in this process. A {@link MemoryStore} shared by several processes would need a
     * conditional write, which the interface does not offer, and there two agents of different
     * processes can still replace one another on a new key.
     *
     * @param key the shared memory key (not namespaced)
     * @param content the memory content, not blank
     * @param agentIds the agent IDs to share with
     * @return a future that completes when stored, or fails with {@link MemoryException} when
     *         another agent owns the key
     * @throws IllegalStateException if memory store not configured
     * @throws NullPointerException if key is null
     * @throws IllegalArgumentException if key or content is blank; thrown by the call,
     *         before the store sees the entry
     * @since 0.6.0
     */
    protected CompletableFuture<Void> shareMemory(String key, String content,
                                                   String... agentIds) {
        ensureMemoryStore();
        requireKey(key);

        var entry = MemoryEntry.builder(content)
            .ownerId(agentId)
            .sharedWith(agentIds)
            .metadata("type", "shared-memory")
            .metadata("created_by", agentId)
            .build();

        String storeKey = "shared:" + key;
        MemoryStore store = memoryStore;
        return CompletableFuture.runAsync(() -> {
                ReentrantLock lock = shareLock(store, storeKey);
                lock.lock();
                try {
                    Optional<MemoryEntry> existing =
                        store.retrieve(storeKey, MemoryScope.SHORT_TERM).join();
                    if (existing.isPresent() && !existing.get().isOwnedBy(agentId)) {
                        throw MemoryException.accessDenied(
                            "shared memory '" + key + "' is owned by " + existing.get().ownerId()
                                + ", not by " + agentId);
                    }
                    store.store(storeKey, entry, MemoryScope.SHORT_TERM).join();
                } finally {
                    lock.unlock();
                }
            }, SHARE_EXECUTOR)
            .whenComplete((v, ex) -> {
                if (ex == null) {
                    log.debug("Shared memory with {} agents: key={}", agentIds.length, key);
                } else {
                    log.error("Failed to share memory: key={}", key, ex);
                }
            });
    }

    /**
     * Recalls a memory from the specified scope.
     *
     * @param key the memory key (will be namespaced automatically)
     * @param scope the memory scope to search in
     * @return a future containing the memory content, or empty if not found
     * @throws IllegalStateException if memory store not configured
     * @throws NullPointerException if key is null
     * @throws IllegalArgumentException if key is blank; thrown by the call, before the
     *         store is called
     * @since 0.6.0
     */
    protected CompletableFuture<Optional<String>> recall(String key, MemoryScope scope) {
        ensureMemoryStore();
        requireKey(key);

        return memoryStore.retrieve(namespaced(key), scope)
            .thenApply(opt -> opt.map(MemoryEntry::content))
            .whenComplete((result, ex) -> {
                if (ex == null) {
                    log.trace("Recalled memory: key={}, scope={}, found={}",
                             key, scope, result.isPresent());
                } else {
                    log.error("Failed to recall memory: key={}, scope={}", key, scope, ex);
                }
            });
    }

    /**
     * Recalls a shared memory.
     *
     * @param key the shared memory key (not namespaced)
     * @return a future containing the memory content, or empty if not found
     * @throws IllegalStateException if memory store not configured
     * @throws NullPointerException if key is null
     * @throws IllegalArgumentException if key is blank; thrown by the call, before the
     *         store is called
     * @since 0.6.0
     */
    protected CompletableFuture<Optional<String>> recallShared(String key) {
        ensureMemoryStore();
        requireKey(key);

        return memoryStore.retrieve("shared:" + key, MemoryScope.SHORT_TERM)
            .thenApply(opt -> opt.filter(e -> e.canAccess(agentId))
                                 .map(MemoryEntry::content))
            .whenComplete((result, ex) -> {
                if (ex == null) {
                    log.trace("Recalled shared memory: key={}, found={}", key, result.isPresent());
                } else {
                    log.error("Failed to recall shared memory: key={}", key, ex);
                }
            });
    }

    /**
     * Searches through agent's memories.
     *
     * @param query the search text
     * @param scope the memory scope to search in
     * @return a future containing matching memory contents
     * @throws IllegalStateException if memory store not configured
     * @since 0.6.0
     */
    protected CompletableFuture<List<String>> searchMemory(String query, MemoryScope scope) {
        ensureMemoryStore();

        var memoryQuery = MemoryQuery.builder()
            .text(query)
            .scope(scope)
            .ownerId(agentId)
            .limit(20)
            .build();

        return memoryStore.search(memoryQuery)
            .thenApply(entries -> entries.stream()
                .map(MemoryEntry::content)
                .toList())
            .whenComplete((results, ex) -> {
                if (ex == null) {
                    log.trace("Searched memory: query={}, scope={}, found={}",
                             query, scope, results.size());
                } else {
                    log.error("Failed to search memory: query={}, scope={}", query, scope, ex);
                }
            });
    }

    /**
     * Searches with custom filters.
     *
     * @param query the memory query
     * @return a future containing matching entries
     * @throws IllegalStateException if memory store not configured
     * @since 0.6.0
     */
    protected CompletableFuture<List<MemoryEntry>> searchMemory(MemoryQuery query) {
        ensureMemoryStore();
        return memoryStore.search(query);
    }

    /**
     * Forgets a memory.
     *
     * @param key the memory key (will be namespaced automatically)
     * @param scope the memory scope
     * @return a future that completes when deleted
     * @throws IllegalStateException if memory store not configured
     * @throws NullPointerException if key is null
     * @throws IllegalArgumentException if key is blank; thrown by the call, before the
     *         store is called
     * @since 0.6.0
     */
    protected CompletableFuture<Void> forget(String key, MemoryScope scope) {
        ensureMemoryStore();
        requireKey(key);

        return memoryStore.delete(namespaced(key), scope)
            .whenComplete((v, ex) -> {
                if (ex == null) {
                    log.trace("Forgot memory: key={}, scope={}", key, scope);
                } else {
                    log.error("Failed to forget memory: key={}, scope={}", key, scope, ex);
                }
            });
    }

    /**
     * Clears all memories in the specified scope.
     *
     * <p><b>Warning:</b> This operation cannot be undone.
     *
     * @param scope the memory scope to clear
     * @return a future that completes when cleared
     * @throws IllegalStateException if memory store not configured
     * @since 0.6.0
     */
    protected CompletableFuture<Void> clearMemory(MemoryScope scope) {
        ensureMemoryStore();

        return memoryStore.clear(scope)
            .whenComplete((v, ex) -> {
                if (ex == null) {
                    log.info("Cleared all {} memories", scope);
                } else {
                    log.error("Failed to clear {} memories", scope, ex);
                }
            });
    }

    /**
     * Gets memory statistics for this agent.
     *
     * @return memory usage statistics
     * @throws IllegalStateException if memory store not configured
     * @since 0.6.0
     */
    public MemoryStats getMemoryStats() {
        ensureMemoryStore();
        return memoryStore.getStats();
    }

    // ========== PRIVATE HELPERS ==========

    private String namespaced(String key) {
        return memoryNamespace + key;
    }

    /**
     * Refuses a null or blank key. The {@code agent:<agentId>:} and {@code shared:} prefixes make
     * every key non-blank by the time the store sees it, so the store's own check cannot catch it.
     */
    private static void requireKey(String key) {
        Objects.requireNonNull(key, "Memory key cannot be null");
        if (key.isBlank()) {
            throw new IllegalArgumentException("Memory key cannot be blank");
        }
    }

    /**
     * The lock {@link #shareMemory} holds between reading a shared key and writing it. The locks
     * are a fixed set chosen by store and key, so they do not grow with the keys; two keys that
     * fall on the same lock only wait for each other.
     */
    private static ReentrantLock shareLock(MemoryStore store, String storeKey) {
        int hash = 31 * System.identityHashCode(store) + storeKey.hashCode();
        return SHARE_LOCKS[Math.floorMod(hash, SHARE_LOCKS.length)];
    }

    private void ensureMemoryStore() {
        if (memoryStore == null) {
            throw new IllegalStateException(
                "MemoryStore not configured. Enable memory feature in runtime configuration " +
                "or call setMemoryStore() during initialization."
            );
        }
    }

    private AgentDescriptor createDefaultDescriptor() {
        return AgentDescriptor.builder(agentId)
            .agentName(agentName)
            .agentType(getClass().getSimpleName())  // Fallback only
            .status(AgentStatus.STOPPED)
            .build();
    }
}
