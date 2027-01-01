package dev.agenor.runtime.dialogue;

import dev.agenor.core.dialogue.DialogueHandler;
import dev.agenor.core.dialogue.DialogueMessage;
import dev.agenor.core.dialogue.Performative;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DialogueHandlerRegistryTest {

    private DialogueHandlerRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new DialogueHandlerRegistry();
    }

    @Test
    void shouldScanAndRegisterHandlers() {
        var handler = new TestHandler();
        registry.scan(handler);

        assertThat(registry.size()).isEqualTo(3);
    }

    @Test
    void shouldDispatchToMatchingHandler() {
        var handler = new TestHandler();
        registry.scan(handler);

        var message = DialogueMessage.builder()
            .senderId("sender")
            .performative(Performative.REQUEST)
            .content("test")
            .build();

        boolean dispatched = registry.dispatch(message);

        assertThat(dispatched).isTrue();
        assertThat(handler.requestReceived.get()).isNotNull();
        assertThat(handler.requestReceived.get().content()).isEqualTo("test");
    }

    @Test
    void shouldNotDispatchToNonMatchingHandler() {
        var handler = new TestHandler();
        registry.scan(handler);

        var message = DialogueMessage.builder()
            .senderId("sender")
            .performative(Performative.CANCEL)
            .build();

        boolean dispatched = registry.dispatch(message);

        // CANCEL is not handled by TestHandler
        assertThat(dispatched).isFalse();
    }

    @Test
    void shouldFilterByProtocol() {
        var handler = new TestHandler();
        registry.scan(handler);

        // CFP without protocol - should not match protocolHandler
        var cfpNoProtocol = DialogueMessage.builder()
            .senderId("sender")
            .performative(Performative.CFP)
            .content("task")
            .build();

        registry.dispatch(cfpNoProtocol);
        assertThat(handler.cfpReceived.get()).isNull();

        // CFP with contract-net protocol - should match
        var cfpWithProtocol = DialogueMessage.builder()
            .senderId("sender")
            .performative(Performative.CFP)
            .content("task")
            .protocol("contract-net")
            .build();

        registry.dispatch(cfpWithProtocol);
        assertThat(handler.cfpReceived.get()).isNotNull();
    }

    @Test
    void shouldRespectPriority() {
        var handler = new PriorityHandler();
        registry.scan(handler);

        var message = DialogueMessage.builder()
            .senderId("sender")
            .performative(Performative.INFORM)
            .build();

        registry.dispatch(message);

        // High priority handler should be called first
        assertThat(handler.callOrder.toString()).isEqualTo("high,low");
    }

    @Test
    void shouldHandleMultiplePerformatives() {
        var handler = new TestHandler();
        registry.scan(handler);

        var request = DialogueMessage.builder()
            .senderId("s").performative(Performative.REQUEST).build();
        var query = DialogueMessage.builder()
            .senderId("s").performative(Performative.QUERY).build();

        registry.dispatch(request);
        registry.dispatch(query);

        assertThat(handler.requestReceived.get()).isNotNull();
        assertThat(handler.queryReceived.get()).isNotNull();
    }

    @Test
    void shouldRegisterHandlersInheritedFromAnAbstractBaseClass() {
        // Given a concrete agent whose @DialogueHandler lives on its abstract base
        var handler = new ConcreteWorker();
        registry.scan(handler);

        assertThat(registry.size()).isEqualTo(2); // one inherited, one declared

        // When a message the base class handles arrives
        boolean dispatched = registry.dispatch(DialogueMessage.builder()
            .senderId("sender")
            .performative(Performative.REQUEST)
            .content("task")
            .build());

        // Then the inherited handler fires exactly once
        assertThat(dispatched).isTrue();
        assertThat(handler.baseCalls.get()).isEqualTo(1);
    }

    @Test
    void shouldRegisterAnOverriddenHandlerOnlyOnce() {
        var handler = new OverridingWorker();
        registry.scan(handler);

        registry.dispatch(DialogueMessage.builder()
            .senderId("sender")
            .performative(Performative.REQUEST)
            .content("task")
            .build());

        assertThat(registry.size()).isEqualTo(1);
        assertThat(handler.overrideCalls.get()).isEqualTo(1);
        assertThat(handler.baseCalls.get()).isZero();
    }

    @Test
    void shouldRegisterAHandlerDeclaredAsAnInterfaceDefaultMethod() {
        // Given a handler that comes from an interface rather than a base class
        var handler = new InterfaceWorker();
        registry.scan(handler);

        // When
        registry.dispatch(DialogueMessage.builder()
            .senderId("sender")
            .performative(Performative.REQUEST)
            .content("task")
            .build());

        // Then it fired: the scan follows interfaces, not only the superclass chain
        assertThat(registry.size()).isEqualTo(1);
        assertThat(handler.defaultCalls.get()).isEqualTo(1);
    }

    @Test
    void shouldNotDoubleRegisterWhenScannedTwice() {
        var handler = new TestHandler();
        registry.scan(handler);
        registry.scan(handler);

        assertThat(registry.size()).isEqualTo(3);
    }

    @Test
    void shouldRethrowTheHandlersOwnExceptionInsteadOfSwallowingIt() {
        // Until 0.37.0 this was caught and logged, so the mailbox saw a success and the
        // transport acknowledged a message whose handler had failed (ADR-033 D-5)
        registry.scan(new ThrowingHandler());

        assertThatThrownBy(() -> registry.dispatch(DialogueMessage.builder()
            .senderId("sender")
            .performative(Performative.REQUEST)
            .build()))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("request failed");
    }

    @Test
    void shouldRunEveryMatchingHandlerAndAttachLaterFailuresAsSuppressed() {
        var handler = new TwoFailingHandlers();
        registry.scan(handler);

        assertThatThrownBy(() -> registry.dispatch(DialogueMessage.builder()
            .senderId("sender")
            .performative(Performative.INFORM)
            .build()))
            .hasMessage("first failed")
            .satisfies(e -> assertThat(e.getSuppressed())
                .singleElement()
                .extracting(Throwable::getMessage)
                .isEqualTo("second failed"));
        assertThat(handler.calls.get()).isEqualTo(2);
    }

    @Test
    void shouldWrapACheckedExceptionKeepingItAsTheCause() {
        registry.scan(new CheckedThrowingHandler());

        assertThatThrownBy(() -> registry.dispatch(DialogueMessage.builder()
            .senderId("sender")
            .performative(Performative.QUERY)
            .build()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("query")
            .hasCauseExactlyInstanceOf(java.io.IOException.class);
    }

    @Test
    void shouldTreatAFailedFutureLikeAThrownException() {
        var handler = new FailingLaterHandlers();
        registry.scan(handler);

        assertThatThrownBy(() -> registry.dispatch(DialogueMessage.builder()
            .senderId("sender")
            .performative(Performative.INFORM)
            .build()))
            .as("the handler's own exception, not the CompletionException around it")
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("first failed later")
            .satisfies(e -> assertThat(e.getSuppressed())
                .singleElement()
                .extracting(Throwable::getMessage)
                .isEqualTo("second failed"));
    }

    @Test
    void shouldStartEveryMatchingHandlerBeforeWaitingForAReturnedFuture() {
        // The second handler completes what the first one returned: waiting on each in turn
        // would never get there
        var handler = new DependentHandlers();
        registry.scan(handler);

        assertThat(registry.dispatch(DialogueMessage.builder()
            .senderId("sender")
            .performative(Performative.INFORM)
            .build())).isTrue();
        assertThat(handler.gate).isCompleted();
    }

    @Test
    void shouldReportOneFailureWhenTwoHandlersReturnTheSameFuture() {
        registry.scan(new SharedFutureHandlers());

        assertThatThrownBy(() -> registry.dispatch(DialogueMessage.builder()
            .senderId("sender")
            .performative(Performative.INFORM)
            .build()))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessage("shared failure")
            .hasNoSuppressedExceptions();
    }

    @Test
    void shouldWrapAnErrorAndStillRunTheOtherHandlers() {
        var handler = new ErrorThrowingHandlers();
        registry.scan(handler);

        assertThatThrownBy(() -> registry.dispatch(DialogueMessage.builder()
            .senderId("sender")
            .performative(Performative.INFORM)
            .build()))
            .isExactlyInstanceOf(IllegalStateException.class)
            .hasMessageContaining("first")
            .hasMessageContaining("NoClassDefFoundError: gone")
            .hasCauseExactlyInstanceOf(NoClassDefFoundError.class);
        assertThat(handler.secondCalls.get()).isEqualTo(1);
    }

    static class ErrorThrowingHandlers {
        final AtomicInteger secondCalls = new AtomicInteger();

        @DialogueHandler(performatives = Performative.INFORM, priority = 10)
        public void first(DialogueMessage msg) {
            throw new NoClassDefFoundError("gone");
        }

        @DialogueHandler(performatives = Performative.INFORM, priority = 1)
        public void second(DialogueMessage msg) {
            secondCalls.incrementAndGet();
        }
    }

    static class SharedFutureHandlers {
        private final CompletableFuture<Void> shared =
            CompletableFuture.failedFuture(new IllegalStateException("shared failure"));

        @DialogueHandler(performatives = Performative.INFORM)
        public CompletableFuture<Void> first(DialogueMessage msg) {
            return shared;
        }

        @DialogueHandler(performatives = Performative.INFORM)
        public CompletableFuture<Void> second(DialogueMessage msg) {
            return shared;
        }
    }

    static class FailingLaterHandlers {
        @DialogueHandler(performatives = Performative.INFORM, priority = 10)
        public CompletableFuture<Void> first(DialogueMessage msg) {
            return CompletableFuture.runAsync(() -> {
                throw new IllegalStateException("first failed later");
            }, CompletableFuture.delayedExecutor(50, TimeUnit.MILLISECONDS));
        }

        @DialogueHandler(performatives = Performative.INFORM, priority = 1)
        public void second(DialogueMessage msg) {
            throw new IllegalArgumentException("second failed");
        }
    }

    static class DependentHandlers {
        final CompletableFuture<Void> gate = new CompletableFuture<>();

        @DialogueHandler(performatives = Performative.INFORM, priority = 10)
        public CompletableFuture<Void> waits(DialogueMessage msg) {
            return gate.orTimeout(5, TimeUnit.SECONDS);
        }

        @DialogueHandler(performatives = Performative.INFORM, priority = 1)
        public void opens(DialogueMessage msg) {
            gate.complete(null);
        }
    }

    static class ThrowingHandler {
        @DialogueHandler(performatives = Performative.REQUEST)
        public void handleRequest(DialogueMessage msg) {
            throw new IllegalStateException("request failed");
        }
    }

    static class TwoFailingHandlers {
        final AtomicInteger calls = new AtomicInteger();

        @DialogueHandler(performatives = Performative.INFORM, priority = 10)
        public void first(DialogueMessage msg) {
            calls.incrementAndGet();
            throw new IllegalStateException("first failed");
        }

        @DialogueHandler(performatives = Performative.INFORM, priority = 1)
        public void second(DialogueMessage msg) {
            calls.incrementAndGet();
            throw new IllegalArgumentException("second failed");
        }
    }

    static class CheckedThrowingHandler {
        @DialogueHandler(performatives = Performative.QUERY)
        public void query(DialogueMessage msg) throws java.io.IOException {
            throw new java.io.IOException("disk gone");
        }
    }

    // Base class carrying a shared handler - the natural OOP pattern
    abstract static class AbstractWorker {
        final AtomicInteger baseCalls = new AtomicInteger();

        @DialogueHandler(performatives = Performative.REQUEST)
        public void handleRequest(DialogueMessage msg) {
            baseCalls.incrementAndGet();
        }
    }

    static class ConcreteWorker extends AbstractWorker {
        final AtomicInteger ownCalls = new AtomicInteger();

        @DialogueHandler(performatives = Performative.QUERY)
        public void handleQuery(DialogueMessage msg) {
            ownCalls.incrementAndGet();
        }
    }

    static class OverridingWorker extends AbstractWorker {
        final AtomicInteger overrideCalls = new AtomicInteger();

        @Override
        @DialogueHandler(performatives = Performative.REQUEST)
        public void handleRequest(DialogueMessage msg) {
            overrideCalls.incrementAndGet();
        }
    }

    // Shared handler on an interface - the other natural way to share one
    interface WorkerCapability {

        void countDefaultCall();

        @DialogueHandler(performatives = Performative.REQUEST)
        default void handleRequest(DialogueMessage msg) {
            countDefaultCall();
        }
    }

    static class InterfaceWorker implements WorkerCapability {
        final AtomicInteger defaultCalls = new AtomicInteger();

        @Override
        public void countDefaultCall() {
            defaultCalls.incrementAndGet();
        }
    }

    // Test handler class
    static class TestHandler {
        final AtomicReference<DialogueMessage> requestReceived = new AtomicReference<>();
        final AtomicReference<DialogueMessage> queryReceived = new AtomicReference<>();
        final AtomicReference<DialogueMessage> cfpReceived = new AtomicReference<>();

        @DialogueHandler(performatives = Performative.REQUEST)
        public void handleRequest(DialogueMessage msg) {
            requestReceived.set(msg);
        }

        @DialogueHandler(performatives = Performative.QUERY)
        public void handleQuery(DialogueMessage msg) {
            queryReceived.set(msg);
        }

        @DialogueHandler(performatives = Performative.CFP, protocol = "contract-net")
        public void handleCfp(DialogueMessage msg) {
            cfpReceived.set(msg);
        }
    }

    // Priority test handler
    static class PriorityHandler {
        final StringBuilder callOrder = new StringBuilder();

        @DialogueHandler(performatives = Performative.INFORM, priority = 10)
        public void highPriority(DialogueMessage msg) {
            if (callOrder.length() > 0) callOrder.append(",");
            callOrder.append("high");
        }

        @DialogueHandler(performatives = Performative.INFORM, priority = 1)
        public void lowPriority(DialogueMessage msg) {
            if (callOrder.length() > 0) callOrder.append(",");
            callOrder.append("low");
        }
    }
}
