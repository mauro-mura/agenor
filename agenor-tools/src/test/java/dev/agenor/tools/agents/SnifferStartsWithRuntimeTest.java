package dev.agenor.tools.agents;

import dev.agenor.core.Message;
import dev.agenor.runtime.AgenorRuntime;
import dev.agenor.runtime.agent.BaseAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A sniffer registered the way {@code SnifferSupport} and {@code CLIExample} register it
 * captures once the runtime starts.
 *
 * <p>The other sniffer tests call {@code start()} on the agent themselves, which is why none of
 * them noticed that {@code autoStart = false} left it stopped inside a runtime: registered,
 * listed, and capturing nothing, so the console showed no traffic in memory either.
 */
@DisplayName("MessageSnifferAgent starts with the runtime it is registered in")
class SnifferStartsWithRuntimeTest {

    private AgenorRuntime runtime;

    @AfterEach
    void tearDown() {
        if (runtime != null && runtime.isRunning()) {
            runtime.stop().join();
        }
    }

    @Test
    @Timeout(10)
    @DisplayName("SnifferSupport.register, then runtime.start(): a published message is captured")
    void registeredSnifferCaptures() throws Exception {
        runtime = AgenorRuntime.builder().build();
        runtime.registerAgent(new BaseAgent("worker", "Worker") { });
        MessageSnifferAgent sniffer = SnifferSupport.register(runtime);

        runtime.start().join();
        var message = Message.builder().topic("orders.new").senderId("worker").content("x").build();
        runtime.getMessageDispatcher().publish(message).join();

        assertThat(sniffer.isRunning()).isTrue();
        var until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (sniffer.getMessageCount() == 0 && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        assertThat(sniffer.getHistory().findById(message.id())).isPresent();
    }
}
