package dev.agenor.adapters.llm.ollama;

import dev.agenor.adapters.llm.LLMSupport;
import dev.agenor.adapters.llm.ToolConversionUtils;
import dev.agenor.core.llm.*;
import dev.agenor.core.memory.llm.ModelTokenLimits;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.model.ollama.OllamaStreamingChatModel;
import dev.langchain4j.data.message.*;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.TokenUsage;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.stream.Collectors;

public class OllamaProvider implements LLMProvider {

    private final OllamaChatModel chatModel;
    private final OllamaStreamingChatModel streamingModel;
    private final String modelName;
    private final String baseUrl;

    /** The model a provider built without {@code modelName} uses. */
    private static final String DEFAULT_MODEL = "llama3.2";

    /**
     * The Ollama models whose context window this provider knows, in the order
     * {@link #getAvailableModels()} lists them. Any other id can still be named; it gets
     * the fallback window unless one is registered with {@link ModelTokenLimits#register}.
     */
    private static final Map<String, Integer> CONTEXT_WINDOWS;

    static {
        Map<String, Integer> windows = new LinkedHashMap<>();
        // Llama 3.x (Meta)
        windows.put("llama3.2",          128_000);
        windows.put("llama3.1",          128_000);
        windows.put("llama3",              8_192);
        // Llama 2 (legacy)
        windows.put("llama2",              4_096);
        // Mistral / Mixtral
        windows.put("mistral",            32_768);
        windows.put("mixtral",            32_768);
        windows.put("mistral-nemo",      128_000);
        // Qwen 2.5 (Alibaba)
        windows.put("qwen2.5",           128_000);
        windows.put("qwen2.5-coder",     128_000);
        // Gemma (Google)
        windows.put("gemma3",              8_192);
        windows.put("gemma2",              8_192);
        windows.put("gemma",               8_192);
        // Phi (Microsoft)
        windows.put("phi4",               16_384);
        windows.put("phi3",                4_096);
        windows.put("phi3.5",              4_096);
        // DeepSeek
        windows.put("deepseek-r1",       128_000);
        windows.put("deepseek-coder-v2", 128_000);
        // Code-focused
        windows.put("codellama",          16_384);
        windows.put("codegemma",           8_192);
        CONTEXT_WINDOWS = Collections.unmodifiableMap(windows);
        CONTEXT_WINDOWS.forEach(ModelTokenLimits::register);
        // Versioned tags share their family's context window; the combinations are open-ended,
        // so only the common ones are registered and none is listed by getAvailableModels().
        ModelTokenLimits.register("llama3.2:1b",    128_000);
        ModelTokenLimits.register("llama3.2:3b",    128_000);
        ModelTokenLimits.register("llama3.1:8b",    128_000);
        ModelTokenLimits.register("llama3.1:70b",   128_000);
        ModelTokenLimits.register("llama3.1:405b",  128_000);
        ModelTokenLimits.register("llama3:8b",        8_192);
        ModelTokenLimits.register("llama3:70b",       8_192);
        ModelTokenLimits.register("llama2:7b",        4_096);
        ModelTokenLimits.register("llama2:13b",       4_096);
        ModelTokenLimits.register("llama2:70b",       4_096);
        ModelTokenLimits.register("mistral:7b",      32_768);
        ModelTokenLimits.register("mixtral:8x7b",    32_768);
        ModelTokenLimits.register("mixtral:8x22b",   65_536);
        ModelTokenLimits.register("qwen2.5:7b",     128_000);
        ModelTokenLimits.register("qwen2.5:72b",    128_000);
        ModelTokenLimits.register("codellama:7b",    16_384);
        ModelTokenLimits.register("codellama:13b",   16_384);
        ModelTokenLimits.register("codellama:34b",   16_384);
    }

    private OllamaProvider(Builder builder) {
        this.modelName = builder.modelName;
        this.baseUrl = builder.baseUrl;

        this.chatModel = OllamaChatModel.builder()
                .baseUrl(builder.baseUrl)
                .modelName(builder.modelName)
                .temperature(builder.temperature)
                .timeout(builder.timeout)
                .logRequests(builder.logRequests)
                .logResponses(builder.logResponses)
                .build();

        this.streamingModel = OllamaStreamingChatModel.builder()
                .baseUrl(builder.baseUrl)
                .modelName(builder.modelName)
                .temperature(builder.temperature)
                .timeout(builder.timeout)
                .logRequests(builder.logRequests)
                .logResponses(builder.logResponses)
                .build();
    }

    @Override
    public CompletableFuture<LLMResponse> chat(LLMRequest request) {
        final String resolvedModel = LLMSupport.resolveModel(request, modelName);
        return LLMSupport.supplyAsync(() -> {
            try {
                List<ChatMessage> messages = convertMessages(request.messages());

                ChatRequest.Builder requestBuilder = ChatRequest.builder()
                        .modelName(resolvedModel)
                        .messages(messages);

                if (request.hasFunctions()) {
                    requestBuilder.toolSpecifications(
                            ToolConversionUtils.convertFunctionsToToolSpecs(request.functions()));
                }
                if (request.temperature() != null) {
                    requestBuilder.temperature(request.temperature());
                }
                if (request.maxTokens() != null) {
                    requestBuilder.maxOutputTokens(request.maxTokens());
                }
                LLMSupport.applyCommonParameters(requestBuilder, request);

                ChatResponse response = chatModel.chat(requestBuilder.build());

                return LLMResponse.builder(
                                UUID.randomUUID().toString(),
                                resolvedModel
                        )
                        .content(response.aiMessage().text())
                        .functionCalls(functionCallsOf(response.aiMessage()))
                        .role(LLMMessage.Role.ASSISTANT)
                        .finishReason(LLMSupport.finishReason(response.metadata() != null ? response.metadata().finishReason() : null))
                        .usage(mapUsage(response.metadata() != null ? response.metadata().tokenUsage() : null))
                        .build();

            } catch (Exception e) {
                throw LLMSupport.wrap(getProviderName(), resolvedModel, e);
            }
        });
    }

    @Override
    public CompletableFuture<Void> chatStream(LLMRequest request, Consumer<StreamingChunk> chunkHandler) {
        CompletableFuture<Void> result = new CompletableFuture<>();

        try {
            List<ChatMessage> messages = convertMessages(request.messages());
            final String resolvedModel = LLMSupport.resolveModel(request, modelName);
            final String streamId = UUID.randomUUID().toString();
            final int[] chunkIndex = {0};

            ChatRequest.Builder requestBuilder = ChatRequest.builder()
                    .modelName(resolvedModel)
                    .messages(messages);

            // Offered so the model can see them; a reply that calls one fails the stream
            // (onCompleteResponse). Leaving them off let the model answer without a tool it needed.
            if (request.hasFunctions()) {
                requestBuilder.toolSpecifications(
                        ToolConversionUtils.convertFunctionsToToolSpecs(request.functions()));
            }
            if (request.temperature() != null) {
                requestBuilder.temperature(request.temperature());
            }
            if (request.maxTokens() != null) {
                requestBuilder.maxOutputTokens(request.maxTokens());
            }
            LLMSupport.applyCommonParameters(requestBuilder, request);

            streamingModel.chat(requestBuilder.build(), new StreamingChatResponseHandler() {
                @Override
                public void onPartialResponse(String partialResponse) {
                    StreamingChunk chunk = StreamingChunk.of(
                            streamId,
                            resolvedModel,
                            partialResponse,
                            chunkIndex[0]++
                    );
                    chunkHandler.accept(chunk);
                }

                @Override
                public void onCompleteResponse(ChatResponse completeResponse) {
                    LLMException call = LLMSupport.streamedFunctionCall(
                            getProviderName(), resolvedModel, completeResponse);
                    if (call != null) {
                        result.completeExceptionally(call);
                        return;
                    }
                    String finishReason = LLMSupport.finalChunkReason(completeResponse);

                    StreamingChunk finalChunk = StreamingChunk.of(
                            streamId,
                            resolvedModel,
                            "",
                            finishReason,
                            chunkIndex[0]
                    );
                    chunkHandler.accept(finalChunk);
                    result.complete(null);
                }

                @Override
                public void onError(Throwable error) {
                    result.completeExceptionally(
                            LLMSupport.wrap(getProviderName(), resolvedModel, error));
                }
            });

        } catch (Exception e) {
            // resolvedModel is not in scope here: this catches a failure building the request
            // itself (message conversion, model resolution), before any model was settled on.
            result.completeExceptionally(LLMSupport.wrap(getProviderName(), modelName, e));
        }

        return result;
    }

    @Override
    public CompletableFuture<List<String>> getAvailableModels() {
        // Base family names only; a versioned tag can still be named freely via
        // modelName(String) — this list is knowledge of context windows, not availability.
        return CompletableFuture.completedFuture(
            List.copyOf(CONTEXT_WINDOWS.keySet())
        );
    }

    @Override
    public String getProviderName() {
        return "Ollama";
    }

    @Override
    public boolean supportsFunctionCalling() {
        // The provider offers the functions; whether the model uses them depends on the model,
        // and Ollama rejects a request with functions to a model without tool support.
        return true;
    }

    @Override
    public boolean supportsStreaming() {
        return true;
    }

    @Override
    public String getDefaultModel() { return DEFAULT_MODEL; }

    private List<ChatMessage> convertMessages(List<LLMMessage> messages) {
        return messages.stream()
                .map(this::convertMessage)
                .collect(Collectors.toList());
    }

    private ChatMessage convertMessage(LLMMessage message) {
        return switch (message.role()) {
            case SYSTEM -> SystemMessage.from(message.content());
            case USER -> UserMessage.from(message.content());
            case ASSISTANT -> message.hasFunctionCalls()
                    ? AiMessage.from(message.content(),
                            ToolConversionUtils.convertFunctionCallsToToolExecutionRequests(message.functionCalls()))
                    : AiMessage.from(message.content());
            case FUNCTION -> ToolConversionUtils
                    .convertFunctionResultToToolExecutionResultMessage(getProviderName(), message);
        };
    }

    /**
     * The calls the model asked for. Ollama does not always give a call an id, and the result
     * sent back is paired to its call by id, so a call without one gets one here.
     */
    private static List<FunctionCall> functionCallsOf(AiMessage aiMessage) {
        if (aiMessage == null || !aiMessage.hasToolExecutionRequests()) {
            return List.of();
        }
        return aiMessage.toolExecutionRequests().stream()
                .map(r -> r.id() == null || r.id().isBlank()
                        ? FunctionCall.of(r.name(), r.arguments())
                        : new FunctionCall(r.id(), r.name(), r.arguments()))
                .toList();
    }

    private LLMResponse.Usage mapUsage(TokenUsage tokenUsage) {
        if (tokenUsage == null) {
            return null;
        }
        return new LLMResponse.Usage(
                tokenUsage.inputTokenCount(),
                tokenUsage.outputTokenCount(),
                tokenUsage.totalTokenCount()
        );
    }

    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        private String baseUrl = "http://localhost:11434";
        private String modelName = DEFAULT_MODEL;
        private Double temperature;
        private Duration timeout = Duration.ofMinutes(5);
        private boolean logRequests = false;
        private boolean logResponses = false;

        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /** The model, by its Ollama tag (e.g. {@code "qwen3:14b"}); default {@code "llama3.2"}. */
        public Builder modelName(String modelName) {
            this.modelName = modelName;
            return this;
        }


        public Builder temperature(double temperature) {
            this.temperature = temperature;
            return this;
        }

        public Builder timeout(Duration timeout) {
            this.timeout = timeout;
            return this;
        }

        public Builder logRequests(boolean logRequests) {
            this.logRequests = logRequests;
            return this;
        }

        public Builder logResponses(boolean logResponses) {
            this.logResponses = logResponses;
            return this;
        }

        public OllamaProvider build() {
            if (baseUrl == null || baseUrl.isBlank()) {
                throw new IllegalArgumentException("Base URL is required");
            }
            if (modelName == null || modelName.isBlank()) {
                throw new IllegalArgumentException("Model name is required");
            }
            return new OllamaProvider(this);
        }
    }
}
