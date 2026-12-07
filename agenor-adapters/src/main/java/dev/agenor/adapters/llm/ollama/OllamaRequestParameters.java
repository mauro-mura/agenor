package dev.agenor.adapters.llm.ollama;

import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.ollama.OllamaChatRequestParameters;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Maps {@link dev.agenor.core.llm.LLMRequest#additionalParameters()} onto the options Ollama
 * takes and the common request shape does not name.
 *
 * <p>The keys are Ollama's own, as its API documents them, so a value read in Ollama's
 * documentation is written here unchanged. LangChain4j's Ollama client has no pass-through map
 * like OpenAI's {@code customParameters}: each option is a typed setter, so only the keys below
 * can reach Ollama.
 *
 * <ul>
 *   <li>{@code num_ctx} (integer): the context window Ollama allocates for this request. Without
 *       it Ollama uses its server default, and truncates a longer prompt from the start without
 *       telling the client.</li>
 *   <li>{@code seed} (integer): sampling seed, for repeatable output at a fixed temperature.</li>
 *   <li>{@code think} (boolean): turns a thinking model's reasoning on or off.</li>
 *   <li>{@code keep_alive} (integer, seconds): how long the model stays loaded after the
 *       request.</li>
 *   <li>{@code top_k} and {@code repeat_last_n} (integer), {@code repeat_penalty} and
 *       {@code min_p} (number): sampling options.</li>
 * </ul>
 *
 * <p>A value of the wrong type fails the request, naming the key. An unknown key is left out,
 * with one warning per key per JVM: a map built for several providers may carry keys meant for
 * another, and failing on them would make that map unusable here.
 */
final class OllamaRequestParameters {

    private static final Logger log = LoggerFactory.getLogger(OllamaRequestParameters.class);

    private static final Set<String> KNOWN = Set.of(
            "num_ctx", "seed", "think", "keep_alive",
            "top_k", "repeat_last_n", "repeat_penalty", "min_p");

    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

    private OllamaRequestParameters() {
    }

    /**
     * Adds the Ollama options in {@code extra} to {@code builder}, if there are any.
     *
     * <p>Composes with the fields set one by one on the builder (temperature, top-p, stop
     * sequences): {@link ChatRequest.Builder} merges both, in either call order.
     *
     * @param builder the request being built for the client
     * @param extra   the caller's additional parameters; {@code null} or empty adds nothing
     * @throws IllegalArgumentException if a known key carries a value of the wrong type
     */
    static void apply(ChatRequest.Builder builder, Map<String, Object> extra) {
        if (extra == null || extra.isEmpty()) {
            return;
        }
        var params = OllamaChatRequestParameters.builder();
        boolean any = false;
        for (var entry : extra.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            switch (key) {
                case "num_ctx" -> params.numCtx(integer(key, value));
                case "seed" -> params.seed(integer(key, value));
                case "think" -> params.think(bool(key, value));
                case "keep_alive" -> params.keepAlive(integer(key, value));
                case "top_k" -> params.topK(integer(key, value));
                case "repeat_last_n" -> params.repeatLastN(integer(key, value));
                case "repeat_penalty" -> params.repeatPenalty(number(key, value));
                case "min_p" -> params.minP(number(key, value));
                default -> {
                    if (WARNED.add(key)) {
                        log.warn("Ollama ignores additional parameter '{}': known keys are {}",
                                key, KNOWN);
                    }
                    continue;
                }
            }
            any = true;
        }
        if (any) {
            builder.parameters(params.build());
        }
    }

    private static Integer integer(String key, Object value) {
        if (value instanceof Integer || value instanceof Long || value instanceof Short
                || value instanceof Byte) {
            return Math.toIntExact(((Number) value).longValue());
        }
        throw wrongType(key, "an integer", value);
    }

    private static Double number(String key, Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        throw wrongType(key, "a number", value);
    }

    private static Boolean bool(String key, Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        throw wrongType(key, "a boolean", value);
    }

    private static IllegalArgumentException wrongType(String key, String expected, Object value) {
        String actual = value == null ? "null" : value.getClass().getSimpleName() + " " + value;
        return new IllegalArgumentException(
                "additional parameter '" + key + "' must be " + expected + ", was " + actual);
    }
}
