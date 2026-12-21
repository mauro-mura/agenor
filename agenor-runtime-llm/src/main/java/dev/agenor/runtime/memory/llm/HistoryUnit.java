package dev.agenor.runtime.memory.llm;

import dev.agenor.core.llm.LLMMessage;
import dev.agenor.core.memory.llm.TokenEstimator;

import java.util.ArrayList;
import java.util.List;

/**
 * The part of a history that is kept or dropped as a whole: one message, or an assistant message
 * with function calls and the results that follow it.
 *
 * <p>Anthropic and OpenAI refuse a request that holds a call without its result, or a result
 * without its call, so whatever trims a history trims it by unit.
 *
 * @param from index of the unit's first message in the history
 * @param messages the unit's messages, in order; never empty
 */
record HistoryUnit(int from, List<LLMMessage> messages) {

    /**
     * Splits a history into units, oldest first.
     *
     * @param history the messages, oldest first
     * @return the units, which together hold every message once
     */
    static List<HistoryUnit> split(List<LLMMessage> history) {
        List<HistoryUnit> units = new ArrayList<>();
        int from = 0;
        while (from < history.size()) {
            int to = from + 1;
            if (history.get(from).hasFunctionCalls()) {
                while (to < history.size() && history.get(to).isFunction()) {
                    to++;
                }
            }
            units.add(new HistoryUnit(from, history.subList(from, to)));
            from = to;
        }
        return units;
    }

    /** Index after the unit's last message. */
    int to() {
        return from + messages.size();
    }

    boolean isSystem() {
        return messages.getFirst().isSystem();
    }

    int tokens(TokenEstimator estimator) {
        return messages.stream().mapToInt(estimator::estimateTokens).sum();
    }
}
