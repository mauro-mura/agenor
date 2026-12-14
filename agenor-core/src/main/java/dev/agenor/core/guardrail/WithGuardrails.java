package dev.agenor.core.guardrail;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declaratively attaches guardrails to an {@code LLMAgent} subclass.
 *
 * <p>{@code AgenorRuntime} reads this annotation at agent registration time,
 * instantiates the listed guardrail classes via their no-arg constructors,
 * builds a {@code GuardrailChain}, and injects it into the agent.
 *
 * <p>Guardrails that require constructor parameters (e.g. a YAML config path) must
 * be configured programmatically via the {@code GuardrailChain} builder instead.
 * Both approaches can be combined: the annotation-derived chain is extended with any
 * programmatically registered guardrails.
 *
 * <p>The annotation declares the chain; it does not apply it. {@code LLMAgent} makes no LLM
 * call of its own, so the subclass calls {@code applyInputGuardrails} on the text before its
 * provider call and {@code applyOutputGuardrails} on the reply after it. A call that skips them
 * reaches the provider, and the caller, unchecked, and nothing reports it.
 *
 * <p>Example:
 * <pre>{@code
 * @WithGuardrails(
 *     input  = { PiiRedactionGuardrail.class, MaxTokensInputGuardrail.class },
 *     output = { ContentPolicyGuardrail.class }
 * )
 * public class FinanceAgent extends LLMAgent {
 *     // ...
 * }
 * }</pre>
 *
 * @see InputGuardrail
 * @see OutputGuardrail
 * @since 0.13.0
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface WithGuardrails {

    /**
     * Input guardrail classes, in declaration order, run by {@code applyInputGuardrails}, which
     * the subclass calls before its LLM call. Each class must have a public no-arg constructor.
     */
    Class<? extends InputGuardrail>[] input() default {};

    /**
     * Output guardrail classes, in declaration order, run by {@code applyOutputGuardrails}, which
     * the subclass calls after its LLM call. Each class must have a public no-arg constructor.
     */
    Class<? extends OutputGuardrail>[] output() default {};
}
