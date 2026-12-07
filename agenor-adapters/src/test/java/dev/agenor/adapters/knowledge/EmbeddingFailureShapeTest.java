package dev.agenor.adapters.knowledge;

import dev.agenor.core.knowledge.EmbeddingException;
import dev.agenor.core.knowledge.EmbeddingException.ErrorType;
import dev.langchain4j.model.embedding.EmbeddingModel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Every embedding failure reaches {@code exceptionally} in one shape: a
 * {@link CompletionException} whose cause is the {@link EmbeddingException}.
 *
 * <p>That is the shape {@code docs/knowledge.md} and the {@code EmbeddingException} Javadoc
 * test for with {@code ex.getCause() instanceof EmbeddingException}. A provider failure had it,
 * because the call runs in {@code supplyAsync}; invalid input handed to {@code embedAll}
 * completed the future with the bare exception, so the documented check missed it. The
 * provider tests did not notice because they call {@code join()}, which wraps either shape the
 * same way. These read the future the way a caller does.
 */
@DisplayName("EmbeddingSupport: a failure reaches exceptionally as the cause of a CompletionException")
class EmbeddingFailureShapeTest {

    private final EmbeddingModel model = mock(EmbeddingModel.class);

    @Test
    @Timeout(5)
    @DisplayName("embedAll of an empty list")
    void emptyBatch() throws Exception {
        assertDocumentedShape(EmbeddingSupport.embedAll("test", model, List.of()), ErrorType.INVALID_INPUT);
    }

    @Test
    @Timeout(5)
    @DisplayName("embedAll of null")
    void nullBatch() throws Exception {
        assertDocumentedShape(EmbeddingSupport.embedAll("test", model, null), ErrorType.INVALID_INPUT);
    }

    @Test
    @Timeout(5)
    @DisplayName("embedAll with one blank text among good ones")
    void blankTextInBatch() throws Exception {
        assertDocumentedShape(EmbeddingSupport.embedAll("test", model, Arrays.asList("ok", "  ")),
                ErrorType.INVALID_INPUT);
    }

    @Test
    @Timeout(5)
    @DisplayName("embedOne of a blank text")
    void blankText() throws Exception {
        assertDocumentedShape(EmbeddingSupport.embedOne("test", model, "  "), ErrorType.INVALID_INPUT);
    }

    @Test
    @Timeout(5)
    @DisplayName("embedAll when the provider fails")
    void providerFailure() throws Exception {
        when(model.embedAll(anyList())).thenThrow(new RuntimeException(new java.net.ConnectException("refused")));

        assertDocumentedShape(EmbeddingSupport.embedAll("test", model, List.of("ok")), ErrorType.NETWORK);
    }

    private static void assertDocumentedShape(CompletableFuture<?> future, ErrorType expected)
            throws Exception {
        Throwable seen = future.handle((value, ex) -> ex).get(2, TimeUnit.SECONDS);

        assertThat(seen).isInstanceOf(CompletionException.class);
        assertThat(seen.getCause()).isInstanceOf(EmbeddingException.class);
        assertThat(((EmbeddingException) seen.getCause()).getErrorType()).isEqualTo(expected);
    }
}
