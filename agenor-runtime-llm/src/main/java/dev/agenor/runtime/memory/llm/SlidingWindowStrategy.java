package dev.agenor.runtime.memory.llm;

import dev.agenor.core.llm.LLMMessage;
import dev.agenor.core.memory.llm.ContextWindowStrategy;
import dev.agenor.core.memory.llm.TokenEstimator;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Sliding window strategy - includes recent messages plus important older ones.
 *
 * <p><b>Algorithm:</b>
 * <ol>
 *   <li>Include most recent messages (up to the last 5) for as long as they fit the budget</li>
 *   <li>Score older messages by importance</li>
 *   <li>Include highest scoring that fit in remaining budget</li>
 * </ol>
 *
 * <p>A function call and its results count as one: both are included, or neither.
 *
 * <p><b>Importance Scoring:</b>
 * <ul>
 *   <li><b>System messages:</b> +10.0 (very important)</li>
 *   <li><b>Function calls:</b> +5.0 (important context)</li>
 *   <li><b>User messages:</b> +1.0 (questions matter)</li>
 *   <li><b>Message length:</b> +0-5.0 (more information)</li>
 * </ul>
 *
 * <p><b>Characteristics:</b>
 * <ul>
 *   <li><b>Pros:</b> Balances recency and importance, preserves key context</li>
 *   <li><b>Cons:</b> Slightly slower, may have gaps in conversation flow</li>
 *   <li><b>Best For:</b> Long conversations where both recent and historical context matter</li>
 *   <li><b>Performance:</b> O(n log n) time (sorting), O(n) space</li>
 *   <li><b>Requires LLM:</b> No</li>
 *   <li><b>Overhead:</b> 0 tokens</li>
 * </ul>
 *
 * <p><b>Example:</b>
 * <pre>{@code
 * ContextWindowStrategy strategy = new SlidingWindowStrategy();
 *
 * List<LLMMessage> selected = strategy.selectMessages(
 *     allMessages,
 *     2000,  // Token budget
 *     estimator
 * );
 *
 * // Or use singleton from factory
 * import static dev.agenor.runtime.memory.llm.ContextWindowStrategies.SLIDING;
 * List<LLMMessage> selected = SLIDING.selectMessages(allMessages, 2000, estimator);
 * }</pre>
 *
 * <p><b>Thread Safety:</b> This class is stateless and thread-safe.
 *
 * @since 0.6.0
 */
public class SlidingWindowStrategy implements ContextWindowStrategy {

    /**
     * Number of recent messages to include ahead of any older one, budget permitting.
     */
    private static final int RECENT_MESSAGE_COUNT = 5;

    /**
     * Create a new sliding window strategy instance.
     */
    public SlidingWindowStrategy() {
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

        // If few messages, use fixed strategy
        if (allMessages.size() <= RECENT_MESSAGE_COUNT) {
            return new FixedWindowStrategy().selectMessages(allMessages, maxTokens, estimator);
        }

        List<HistoryUnit> units = HistoryUnit.split(allMessages);
        boolean[] keep = new boolean[allMessages.size()];
        int currentTokens = 0;

        // 1. Most recent messages first, newest backwards, for as long as they fit
        int recentLimit = allMessages.size() - RECENT_MESSAGE_COUNT;
        int olderUnits = units.size();
        while (olderUnits > 0 && units.get(olderUnits - 1).to() > recentLimit) {
            HistoryUnit unit = units.get(olderUnits - 1);
            int unitTokens = unit.tokens(estimator);
            if (currentTokens + unitTokens > maxTokens) {
                break;
            }
            currentTokens += unitTokens;
            Arrays.fill(keep, unit.from(), unit.to(), true);
            olderUnits--;
        }

        // 2. If budget allows, add the most important of what step 1 left out
        if (currentTokens < maxTokens && olderUnits > 0) {
            List<ScoredUnit> scored = new ArrayList<>();
            for (HistoryUnit unit : units.subList(0, olderUnits)) {
                scored.add(new ScoredUnit(unit, scoreImportance(unit), unit.tokens(estimator)));
            }

            // Sort by importance (descending)
            scored.sort((a, b) -> Double.compare(b.score, a.score));

            // Add highest scoring that fit in budget
            for (ScoredUnit candidate : scored) {
                if (currentTokens + candidate.tokens <= maxTokens) {
                    Arrays.fill(keep, candidate.unit.from(), candidate.unit.to(), true);
                    currentTokens += candidate.tokens;
                }
            }
        }

        // Each stays where it was, so the order is the conversation's
        List<LLMMessage> selected = new ArrayList<>();
        for (int i = 0; i < keep.length; i++) {
            if (keep[i]) {
                selected.add(allMessages.get(i));
            }
        }
        return selected;
    }

    /**
     * Score a unit's importance: that of its most important message.
     */
    private double scoreImportance(HistoryUnit unit) {
        return unit.messages().stream()
                .mapToDouble(this::scoreMessageImportance)
                .max()
                .orElseThrow();
    }

    /**
     * Score a message's importance for inclusion in context.
     *
     * @param message the message to score
     * @return importance score (higher = more important)
     */
    private double scoreMessageImportance(LLMMessage message) {
        double score = 1.0;  // Base score

        // System messages are very important (setup, instructions)
        if (message.role() == LLMMessage.Role.SYSTEM) {
            score += 10.0;
        }

        // Function calls are important (actions, tool use)
        if (message.hasFunctionCalls()) {
            score += 5.0;
        }

        // User messages slightly more important than assistant
        // (user questions drive the conversation)
        if (message.role() == LLMMessage.Role.USER) {
            score += 1.0;
        }

        // Longer messages contain more information
        if (message.content() != null) {
            score += Math.min(5.0, message.content().length() / 500.0);
        }

        return score;
    }

    @Override
    public String getName() {
        return "sliding";
    }

    @Override
    public boolean requiresLLM() {
        return false;
    }

    @Override
    public int getOverheadTokens() {
        return 0;
    }

    /**
     * Internal record for scoring units.
     */
    private record ScoredUnit(HistoryUnit unit, double score, int tokens) {}
}
