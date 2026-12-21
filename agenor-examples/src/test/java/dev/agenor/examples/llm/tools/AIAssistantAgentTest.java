package dev.agenor.examples.llm.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import dev.agenor.core.llm.FunctionCall;
import dev.agenor.core.llm.LLMException;
import dev.agenor.core.llm.LLMMessage;
import dev.agenor.core.llm.LLMRequest;
import dev.agenor.runtime.llm.ScriptedLLMProvider;
import dev.agenor.runtime.llm.ToolLoop;

/**
 * Pins how {@link AIAssistantAgent} uses {@link ToolLoop} and keeps its history, against a scripted provider.
 *
 * <p>A model that chains calls one at a time (observed with gpt-oss on Groq: London, then Rome)
 * asks for a second tool on the follow-up request. That request used to carry no functions, so a
 * real server answered 400 and the turn was lost; a mocked client never showed it.
 */
class AIAssistantAgentTest {

    private static FunctionCall weather(String id, String city) {
        return new FunctionCall(id, "get_weather", "{\"location\":\"" + city + "\"}");
    }

    @Test
    void shouldKeepToolsOnTheFollowUpAndRunChainedCalls() throws Exception {
        ScriptedLLMProvider provider = ScriptedLLMProvider.create()
            .replyCalls(weather("call-1", "London"))
            .replyCalls(weather("call-2", "Rome"))
            .reply("London and Rome are both fine.");
        AIAssistantAgent agent = new AIAssistantAgent(provider);

        String answer = agent.processUserRequest("Weather in London then Rome?", "c1")
            .get(5, TimeUnit.SECONDS);

        assertThat(answer).isEqualTo("London and Rome are both fine.");
        assertThat(provider.requests()).hasSize(3);
        assertThat(provider.requests())
            .allSatisfy(request -> assertThat(request.functions()).hasSize(4));
    }

    @Test
    void shouldStopAfterTheToolBudgetInsteadOfLoopingForever() throws Exception {
        ScriptedLLMProvider provider = ScriptedLLMProvider.create();
        for (int call = 0; call <= ToolLoop.DEFAULT_MAX_ROUNDS; call++) {
            provider.replyCalls(weather("call-" + call, "London"));
        }
        AIAssistantAgent agent = new AIAssistantAgent(provider);

        String answer = agent.processUserRequest("Never stop", "c2").get(5, TimeUnit.SECONDS);

        assertThat(answer).contains("tool");
        assertThat(provider.requests()).hasSize(ToolLoop.DEFAULT_MAX_ROUNDS + 1);
    }

    @Test
    void shouldDropWholeTurnsWhenTheHistoryIsFull() throws Exception {
        ScriptedLLMProvider provider = ScriptedLLMProvider.create();
        AIAssistantAgent agent = new AIAssistantAgent(provider);

        // Turns of 4 and 2 messages, so that the limit falls inside an exchange at some point
        for (int turn = 0; turn < 12; turn++) {
            if (turn % 2 == 0) {
                provider.replyCalls(weather("call-" + turn, "London"));
            }
            provider.reply("answer " + turn);
            agent.processUserRequest("question " + turn, "c" + turn).get(5, TimeUnit.SECONDS);
        }

        assertThat(provider.requests()).allSatisfy(request -> {
            List<LLMMessage> messages = request.messages();
            assertThat(messages.get(0).isUser()).isTrue();
            assertThat(messages.stream().filter(LLMMessage::isFunction).map(LLMMessage::functionCallId))
                .containsExactlyElementsOf(messages.stream().filter(LLMMessage::hasFunctionCalls)
                    .map(message -> message.functionCalls().get(0).id()).toList());
        });
        LLMRequest last = provider.requests().get(provider.requests().size() - 1);
        assertThat(last.messages()).hasSizeLessThanOrEqualTo(AIAssistantAgent.MAX_HISTORY_SIZE + 1);
        assertThat(last.messages()).contains(LLMMessage.assistant("answer 10"))
            .doesNotContain(LLMMessage.user("question 0"));
    }

    @Test
    void shouldLeaveNothingInTheHistoryWhenATurnFails() throws Exception {
        ScriptedLLMProvider provider = ScriptedLLMProvider.create()
            .fail(LLMException.rateLimit("OpenAI", "slow down"))
            .reply("Hello.");
        AIAssistantAgent agent = new AIAssistantAgent(provider);

        assertThatThrownBy(() -> agent.processUserRequest("lost", "c1").get(5, TimeUnit.SECONDS))
            .hasCauseInstanceOf(LLMException.class);
        agent.processUserRequest("hi", "c2").get(5, TimeUnit.SECONDS);

        assertThat(provider.requests().get(1).messages()).containsExactly(LLMMessage.user("hi"));
    }
}
