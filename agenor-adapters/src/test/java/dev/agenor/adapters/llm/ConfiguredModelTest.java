package dev.agenor.adapters.llm;

import static org.assertj.core.api.Assertions.assertThat;

import dev.agenor.core.llm.LLMProvider;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A provider built with a model name reports that model: a caller that copies
 * {@link LLMProvider#getDefaultModel()} into a request reaches what it configured.
 */
class ConfiguredModelTest {

    static Stream<LLMProvider> providersBuiltWithAModel() {
        return Stream.of(
                LLMProviderFactory.openai().apiKey("test-key").modelName("configured-model").build(),
                LLMProviderFactory.anthropic().apiKey("test-key").modelName("configured-model").build(),
                LLMProviderFactory.ollama().modelName("configured-model").build());
    }

    @ParameterizedTest
    @MethodSource("providersBuiltWithAModel")
    void reportsTheModelItWasBuiltWith(LLMProvider provider) {
        assertThat(provider.getDefaultModel()).isEqualTo("configured-model");
        assertThat(provider.getAvailableModels().join()).containsExactly("configured-model");
    }
}
