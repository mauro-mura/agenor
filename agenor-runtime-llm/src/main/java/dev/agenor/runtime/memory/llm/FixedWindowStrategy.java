package dev.agenor.runtime.memory.llm;

import dev.agenor.core.llm.LLMMessage;
import dev.agenor.core.memory.llm.ContextWindowStrategy;
import dev.agenor.core.memory.llm.TokenEstimator;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Fixed window strategy - includes system messages plus the last N messages that fit in budget.
 *
 * <p><b>Algorithm:</b>
 * <ol>
 *   <li>Include system messages, oldest first, skipping any that does not fit</li>
 *   <li>Add the others from the most recent, while under token budget</li>
 *   <li>Stop when budget would be exceeded</li>
 * </ol>
 *
 * <p>A function call and its results count as one: both are included, or neither.
 *
 * <p><b>Characteristics:</b>
 * <ul>
 *   <li><b>Pros:</b> Simple, fast, predictable</li>
 *   <li><b>Cons:</b> May lose important early context</li>
 *   <li><b>Best For:</b> Short conversations, when recent context is most important</li>
 *   <li><b>Performance:</b> O(n) time, O(n) space</li>
 *   <li><b>Requires LLM:</b> No</li>
 *   <li><b>Overhead:</b> 0 tokens</li>
 * </ul>
 *
 * <p><b>Example:</b>
 * <pre>{@code
 * ContextWindowStrategy strategy = new FixedWindowStrategy();
 *
 * List<LLMMessage> selected = strategy.selectMessages(
 *     allMessages,
 *     2000,  // Token budget
 *     estimator
 * );
 *
 * // Or use singleton from factory
 * import static dev.agenor.runtime.memory.llm.ContextWindowStrategies.FIXED;
 * List<LLMMessage> selected = FIXED.selectMessages(allMessages, 2000, estimator);
 * }</pre>
 *
 * <p><b>Thread Safety:</b> This class is stateless and thread-safe.
 *
 * @since 0.6.0
 */
public class FixedWindowStrategy implements ContextWindowStrategy {

    /**
     * Create a new fixed window strategy instance.
     */
    public FixedWindowStrategy() {
        // Stateless - no initialization needed
    }

    @Override
    public List<LLMMessage> selectMessages(
        List<LLMMessage> allMessages,
        int maxTokens,
        TokenEstimator estimator
    ) {
        // Validate parameters
        if (allMessages == null) {
            throw new IllegalArgumentException("allMessages cannot be null");
        }
        if (maxTokens <= 0) {
            throw new IllegalArgumentException("maxTokens must be positive");
        }
        if (estimator == null) {
            throw new IllegalArgumentException("estimator cannot be null");
        }

        // Handle empty list
        if (allMessages.isEmpty()) {
            return List.of();
        }

        boolean[] keep = new boolean[allMessages.size()];
        int currentTokens = 0;

        // System messages first, oldest first: they hold the instructions (ADR-010)
        for (int i = 0; i < allMessages.size(); i++) {
            LLMMessage msg = allMessages.get(i);
            if (msg.role() == LLMMessage.Role.SYSTEM) {
                int msgTokens = estimator.estimateTokens(msg);
                if (currentTokens + msgTokens <= maxTokens) {
                    keep[i] = true;
                    currentTokens += msgTokens;
                }
            }
        }

        // Then the rest from the end (most recent) until budget exhausted
        for (HistoryUnit unit : HistoryUnit.split(allMessages).reversed()) {
            if (unit.isSystem()) {
                continue;
            }
            int unitTokens = unit.tokens(estimator);
            if (currentTokens + unitTokens > maxTokens) {
                break;  // Budget exhausted
            }
            Arrays.fill(keep, unit.from(), unit.to(), true);
            currentTokens += unitTokens;
        }

        // Each stays where it was, so the order is the conversation's
        List<LLMMessage> selected = new ArrayList<>();
        for (int i = 0; i < allMessages.size(); i++) {
            if (keep[i]) {
                selected.add(allMessages.get(i));
            }
        }
        return selected;
    }

    @Override
    public String getName() {
        return "fixed";
    }

    @Override
    public boolean requiresLLM() {
        return false;
    }

    @Override
    public int getOverheadTokens() {
        return 0;
    }
}
