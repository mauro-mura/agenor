package dev.agenor.runtime.dialogue;

import dev.agenor.core.dialogue.DialogueHandler;
import dev.agenor.core.dialogue.DialogueMessage;
import dev.agenor.core.dialogue.Performative;
import dev.agenor.runtime.support.MethodHierarchy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Registry for dialogue message handlers discovered from @DialogueHandler annotations.
 *
 * @since 0.5.0
 */
public class DialogueHandlerRegistry {

    private static final Logger log = LoggerFactory.getLogger(DialogueHandlerRegistry.class);

    private final List<HandlerEntry> handlers = new ArrayList<>();
    private final Map<String, List<HandlerEntry>> byProtocol = new ConcurrentHashMap<>();
    private final Map<Performative, List<HandlerEntry>> byPerformative = new ConcurrentHashMap<>();

    /**
     * Scans an object for @DialogueHandler annotated methods and registers them.
     *
     * <p>The whole class hierarchy is walked, so handlers declared on an abstract base
     * agent are registered for its concrete subclasses too. Each method signature is
     * considered once, at its most-derived declaration: an override wins over the method
     * it overrides and is never registered twice. Invocation stays virtual, so registering
     * a base-class {@code Method} still dispatches to the override.
     *
     * <p>Scanning replaces any previously registered handlers, so calling it twice on the
     * same target does not double-dispatch.
     *
     * @param target the object to scan
     */
    public void scan(Object target) {
        handlers.clear();
        byProtocol.clear();
        byPerformative.clear();

        Class<?> clazz = target.getClass();

        for (Method method : MethodHierarchy.mostDerivedMethods(clazz)) {
            DialogueHandler annotation = method.getAnnotation(DialogueHandler.class);
            if (annotation != null) {
                registerHandler(target, method, annotation);
            }
        }

        // Sort by priority (descending)
        handlers.sort(Comparator.comparingInt(HandlerEntry::priority).reversed());
        byProtocol.values().forEach(list ->
            list.sort(Comparator.comparingInt(HandlerEntry::priority).reversed()));
        byPerformative.values().forEach(list ->
            list.sort(Comparator.comparingInt(HandlerEntry::priority).reversed()));

        log.debug("Registered {} dialogue handlers for {}", handlers.size(), clazz.getSimpleName());
    }

    /**
     * Registers a handler method.
     */
    private void registerHandler(Object target, Method method, DialogueHandler annotation) {
        // Validate method signature
        Class<?>[] params = method.getParameterTypes();
        if (params.length != 1 || !DialogueMessage.class.isAssignableFrom(params[0])) {
            log.warn("Invalid @DialogueHandler method signature: {} - must accept DialogueMessage",
                method.getName());
            return;
        }

        method.setAccessible(true);

        Set<Performative> performatives = annotation.performatives().length > 0
            ? Set.of(annotation.performatives())
            : Set.of(Performative.values()); // all if empty

        String protocol = annotation.protocol().isEmpty() ? null : annotation.protocol();

        // Rethrows what the handler threw, not the reflective wrapper: InvocationTargetException
        // has no message of its own, so logging it read "...: null", and a dead letter
        // recording it would name the wrapper instead of the failure.
        Function<DialogueMessage, CompletableFuture<?>> invoker = msg -> {
            try {
                // A handler that returns a stage is still running: dispatch() waits for it
                return method.invoke(target, msg) instanceof CompletionStage<?> stage
                    ? stage.toCompletableFuture()
                    : CompletableFuture.completedFuture(null);
            } catch (InvocationTargetException e) {
                throw unchecked(method, e.getCause());
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(
                    "Cannot invoke @DialogueHandler " + method.getName(), e);
            }
        };

        var entry = new HandlerEntry(
            method.getName(),
            performatives,
            protocol,
            annotation.priority(),
            invoker
        );

        handlers.add(entry);

        // Index by protocol
        if (protocol != null) {
            byProtocol.computeIfAbsent(protocol, k -> new ArrayList<>()).add(entry);
        }

        // Index by performative
        for (Performative perf : performatives) {
            byPerformative.computeIfAbsent(perf, k -> new ArrayList<>()).add(entry);
        }

        log.debug("Registered dialogue handler: {} for performatives={}, protocol={}",
            method.getName(), performatives, protocol);
    }

    private static RuntimeException unchecked(Method method, Throwable cause) {
        if (cause instanceof RuntimeException runtime) {
            return runtime;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        return wrapped(method.getName(), cause);
    }

    /** What a returned stage failed with, without the {@link CompletionException} around it. */
    private static RuntimeException stageFailure(String handlerName, CompletionException e) {
        var cause = e.getCause();
        if (cause == null) {
            return e;
        }
        return cause instanceof RuntimeException runtime ? runtime : wrapped(handlerName, cause);
    }

    private static RuntimeException wrapped(String handlerName, Throwable cause) {
        return new IllegalStateException(
            "@DialogueHandler " + handlerName + " failed: " + cause, cause);
    }

    /**
     * Dispatches a message to matching handlers, and returns when they are done.
     *
     * <p>A handler that returns a {@link CompletionStage} is done when the stage completes, not
     * when the method returns. Every matching handler is started, in priority order, before any
     * stage is waited for. The wait blocks the calling thread, which for a message that came
     * through an agent's mailbox is a virtual thread of its own. That wait is what puts
     * asynchronous work inside ADR-033: its failure reaches the transport, it counts against the
     * mailbox's bound on concurrent handlers, and an orderly stop waits for it.
     *
     * <p>Every matching handler runs even when an earlier one fails, but a failure is not
     * swallowed: the first is rethrown with the rest attached as suppressed, so the mailbox can
     * fail this message's outcome and the transport can redeliver or dead-letter it — the same
     * guarantee ADR-033 D-5 gives an {@code @AgenorMessageHandler}.
     *
     * @param message the message to dispatch
     * @return true if at least one handler was invoked
     * @throws RuntimeException the first handler failure, when any handler fails
     */
    public boolean dispatch(DialogueMessage message) {
        List<HandlerEntry> matching = findMatchingHandlers(message);

        if (matching.isEmpty()) {
            return false;
        }

        List<CompletableFuture<?>> running = new ArrayList<>(matching.size());
        for (HandlerEntry handler : matching) {
            try {
                running.add(handler.invoker.apply(message));
            } catch (RuntimeException e) {
                running.add(CompletableFuture.failedFuture(e));
            }
        }

        RuntimeException failure = null;
        for (int i = 0; i < matching.size(); i++) {
            HandlerEntry handler = matching.get(i);
            try {
                running.get(i).join();
            } catch (RuntimeException thrown) {
                RuntimeException e = thrown instanceof CompletionException completion
                    ? stageFailure(handler.name, completion)
                    : thrown;
                log.error("@DialogueHandler {} failed on {} from {}: {}",
                    handler.name, message.performative(), message.senderId(), e.toString(), e);
                if (failure == null) {
                    failure = e;
                } else if (failure != e) { // two handlers may return the same future
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }

        return true;
    }

    /**
     * Finds handlers that match the given message.
     */
    private List<HandlerEntry> findMatchingHandlers(DialogueMessage message) {
        List<HandlerEntry> result = new ArrayList<>();

        for (HandlerEntry handler : handlers) {
            if (matches(handler, message)) {
                result.add(handler);
            }
        }

        return result;
    }

    /**
     * Checks if a handler matches a message.
     */
    private boolean matches(HandlerEntry handler, DialogueMessage message) {
        // Check performative
        if (!handler.performatives.contains(message.performative())) {
            return false;
        }

        // Check protocol (null handler.protocol means "any protocol")
        if (handler.protocol != null) {
            String msgProtocol = message.protocol();
            if (msgProtocol == null || !handler.protocol.equals(msgProtocol)) {
                return false;
            }
        }

        return true;
    }

    /**
     * @return number of registered handlers
     */
    public int size() {
        return handlers.size();
    }

    /**
     * Internal handler entry.
     */
    private record HandlerEntry(
        String name,
        Set<Performative> performatives,
        String protocol,
        int priority,
        Function<DialogueMessage, CompletableFuture<?>> invoker
    ) {}
}
