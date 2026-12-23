package dev.agenor.adapters.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.agenor.core.llm.LLMProvider;
import dev.agenor.core.memory.llm.ModelTokenLimits;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * A provider cannot be built without a model name, and reports the one it was given: a caller
 * that copies {@link LLMProvider#getDefaultModel()} into a request reaches what it configured.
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

    static Stream<Function<String, LLMProvider>> buildersGivenAModel() {
        return Stream.of(
                model -> LLMProviderFactory.openai().apiKey("test-key").modelName(model).build(),
                model -> LLMProviderFactory.anthropic().apiKey("test-key").modelName(model).build(),
                model -> LLMProviderFactory.ollama().modelName(model).build());
    }

    @ParameterizedTest
    @MethodSource("buildersGivenAModel")
    void aModelNameIsRequired(Function<String, LLMProvider> build) {
        for (String missing : new String[] {null, "", "  "}) {
            assertThatThrownBy(() -> build.apply(missing))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Model name is required");
        }
    }

    static Stream<Runnable> buildersGivenNoModel() {
        return Stream.of(
                () -> LLMProviderFactory.openai().apiKey("test-key").build(),
                () -> LLMProviderFactory.anthropic().apiKey("test-key").build(),
                () -> LLMProviderFactory.ollama().build());
    }

    @ParameterizedTest
    @MethodSource("buildersGivenNoModel")
    void thereIsNoDefaultModel(Runnable build) {
        assertThatThrownBy(build::run)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Model name is required");
    }

    /** An adapter cannot know the window of a model it does not know: the application registers it. */
    @ParameterizedTest
    @MethodSource("providersBuiltWithAModel")
    void registersNoContextWindow(LLMProvider provider) {
        assertThat(ModelTokenLimits.isKnown(provider.getDefaultModel())).isFalse();
    }
}
