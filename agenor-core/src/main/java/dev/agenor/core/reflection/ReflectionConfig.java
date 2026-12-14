package dev.agenor.core.reflection;

/**
 * Configuration for the Generate → Critique → Revise reflection loop.
 *
 * <p>Pass an instance of this record to {@link ReflectionStrategy#critique} to control
 * the quality threshold and the critique instructions. One call to {@code critique} makes one
 * critique: the loop is the caller's, and {@link #maxIterations()} is the bound it should use.
 *
 * <p>Use {@link #defaults()} for sensible out-of-the-box settings, or construct a
 * custom instance when fine-grained control is needed:
 *
 * <pre>{@code
 * // Default: 2 iterations, threshold 0.8, built-in critique prompt
 * ReflectionConfig config = ReflectionConfig.defaults();
 *
 * // Custom: stricter quality bar, more iterations, domain-specific instructions
 * ReflectionConfig config = new ReflectionConfig(
 *     3,
 *     0.9,
 *     "Evaluate the output for factual accuracy and completeness. " +
 *     "Reply with detailed feedback, then 'score: X.X' on the last line.");
 *
 * String output = generate(task);
 * for (int i = 0; i < config.maxIterations(); i++) {
 *     CritiqueResult critique = strategy.critique(output, task, config).join();
 *     if (!critique.shouldRevise()) {
 *         break;
 *     }
 *     output = revise(output, critique.feedback());
 * }
 * }</pre>
 *
 * @param maxIterations  how many critique-and-revise rounds the caller's loop should run at
 *                       most; must be {@code >= 1}. No framework code reads it: a
 *                       {@link ReflectionStrategy} makes one critique per call
 * @param scoreThreshold minimum {@link CritiqueResult#score()} for early stop;
 *                       must be in {@code [0.0, 1.0]}
 * @param critiquePrompt instructions for the critique, sent in place of the default ones, or
 *                       {@code null} to use the default prompt defined in
 *                       {@code DefaultReflectionStrategy}. It is not a template: the task and
 *                       the output are appended after it, so it should not repeat them
 *
 * @see ReflectionStrategy
 * @see CritiqueResult
 *
 * @since 0.12.0
 */
public record ReflectionConfig(
        int maxIterations,
        double scoreThreshold,
        String critiquePrompt) {

    /**
     * Compact constructor — validates fields.
     */
    public ReflectionConfig {
        if (maxIterations < 1) {
            throw new IllegalArgumentException(
                    "maxIterations must be >= 1 but was: " + maxIterations);
        }
        if (scoreThreshold < 0.0 || scoreThreshold > 1.0) {
            throw new IllegalArgumentException(
                    "scoreThreshold must be in [0.0, 1.0] but was: " + scoreThreshold);
        }
    }

    /**
     * Returns a {@code ReflectionConfig} with sensible defaults:
     * <ul>
     *   <li>{@code maxIterations = 2}</li>
     *   <li>{@code scoreThreshold = 0.8}</li>
     *   <li>{@code critiquePrompt = null} (uses built-in template)</li>
     * </ul>
     *
     * @return default configuration instance
     */
    public static ReflectionConfig defaults() {
        return new ReflectionConfig(2, 0.8, null);
    }

    /**
     * Returns {@code true} if a custom critique prompt has been provided.
     *
     * @return {@code true} when {@code critiquePrompt} is non-null and non-blank
     */
    public boolean hasCustomPrompt() {
        return critiquePrompt != null && !critiquePrompt.isBlank();
    }
}
