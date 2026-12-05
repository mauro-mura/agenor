package dev.agenor.adapters.llm.anthropic;

import dev.agenor.adapters.llm.LLMSupport;
import dev.agenor.adapters.llm.ToolConversionUtils;
import dev.agenor.core.llm.*;
import dev.agenor.core.memory.llm.ModelTokenLimits;
import dev.langchain4j.model.anthropic.AnthropicChatModel;
import dev.langchain4j.model.anthropic.AnthropicStreamingChatModel;
import dev.langchain4j.data.message.*;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.stream.Collectors;

public class AnthropicProvider implements LLMProvider {

    private final AnthropicChatModel chatModel;
    private final AnthropicStreamingChatModel streamingModel;
    private final String modelName;

    /** The model a provider built without {@code modelName} uses. */
    private static final String DEFAULT_MODEL = "claude-sonnet-4-6";

    /**
     * The Anthropic models whose context window this provider knows, in the order
     * {@link #getAvailableModels()} lists them. Any other id can still be named; it gets
     * the fallback window unless one is registered with {@link ModelTokenLimits#register}.
     */
    private static final Map<String, Integer> CONTEXT_WINDOWS;

    static {
        Map<String, Integer> windows = new LinkedHashMap<>();
        // Claude 4.x family
        windows.put("claude-opus-4-6",            200_000);
        windows.put("claude-sonnet-4-6",          200_000);
        windows.put("claude-opus-4-5-20251101",   200_000);
        windows.put("claude-opus-4-1",            200_000);
        windows.put("claude-opus-4-20250514",     200_000);
        windows.put("claude-sonnet-4-5",          200_000);
        windows.put("claude-sonnet-4-20250514",   200_000);
        windows.put("claude-haiku-4-5-20251001",  200_000);
        // Claude 3.x family
        windows.put("claude-3-7-sonnet-20250219", 200_000);
        windows.put("claude-3-5-sonnet-20241022", 200_000);
        windows.put("claude-3-5-haiku-20241022",  200_000);
        windows.put("claude-3-5-sonnet-20240620", 200_000);
        windows.put("claude-3-opus-20240229",     200_000);
        windows.put("claude-3-haiku-20240307",    200_000);
        // Claude 2.x (legacy)
        windows.put("claude-2.1",                 200_000);
        windows.put("claude-2.0",                 100_000);
        windows.put("claude-instant-1.2",         100_000);
        CONTEXT_WINDOWS = Collections.unmodifiableMap(windows);
        CONTEXT_WINDOWS.forEach(ModelTokenLimits::register);
    }

    private AnthropicProvider(Builder builder) {
        this.modelName = builder.modelName;
        this.chatModel = AnthropicChatModel.builder()
                .apiKey(builder.apiKey)
                .baseUrl(builder.baseUrl)
                .modelName(builder.modelName)
                .temperature(builder.temperature)
                .maxTokens(builder.maxTokens)
                .timeout(builder.timeout)
                .logRequests(builder.logRequests)
                .logResponses(builder.logResponses)
                .build();

        this.streamingModel = AnthropicStreamingChatModel.builder()
                .apiKey(builder.apiKey)
                .baseUrl(builder.baseUrl)
                .modelName(builder.modelName)
                .temperature(builder.temperature)
                .maxTokens(builder.maxTokens)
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
                ChatRequest.Builder chatRequestBuilder = ChatRequest.builder()
                        .modelName(resolvedModel)
                        .messages(convertMessages(request));

                // ✅ ADD FUNCTION CALLING SUPPORT
                if (request.hasFunctions()) {
                    List<ToolSpecification> toolSpecs = ToolConversionUtils.convertFunctionsToToolSpecs(request.functions());
                    chatRequestBuilder.toolSpecifications(toolSpecs);
                }
                LLMSupport.applyCommonParameters(chatRequestBuilder, request);

                ChatResponse response = chatModel.chat(chatRequestBuilder.build());

                LLMResponse.Builder builder = LLMResponse.builder(
                        LLMSupport.orGeneratedId(response.id()), resolvedModel);
                builder.role(LLMMessage.Role.ASSISTANT);

                if (response.aiMessage() != null && response.aiMessage().text() != null) {
                    builder.content(response.aiMessage().text());
                }

                // Handle tool execution requests (function calls)
                if (response.aiMessage() != null && response.aiMessage().hasToolExecutionRequests()) {
                    List<FunctionCall> functionCalls = new ArrayList<>();
                    response.aiMessage().toolExecutionRequests().forEach(toolExecutionRequest -> {
                        functionCalls.add(new FunctionCall(
                                toolExecutionRequest.id(),
                                toolExecutionRequest.name(),
                                toolExecutionRequest.arguments()
                        ));
                    });
                    builder.functionCalls(functionCalls);
                }

                if (response.tokenUsage() != null) {
                    builder.usage(
                            response.tokenUsage().inputTokenCount(),
                            response.tokenUsage().outputTokenCount(),
                            response.tokenUsage().totalTokenCount()
                    );
                }

                if (response.finishReason() != null) {
                    builder.finishReason(LLMSupport.finishReason(response.finishReason()));
                }

                Map<String, Object> metadata = new HashMap<>();
                builder.metadata(metadata);
                return builder.build();
            } catch (Exception e) {
                throw LLMSupport.wrap(getProviderName(), resolvedModel, e);
            }
        });
    }

    @Override
    public CompletableFuture<Void> chatStream(LLMRequest request, Consumer<StreamingChunk> handler) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        final String streamId = UUID.randomUUID().toString();
        final String resolvedModel = LLMSupport.resolveModel(request, modelName);
        final int[] idx = new int[] { 0 };
        final boolean[] sawPartial = new boolean[] { false };

        ChatRequest.Builder chatRequestBuilder = ChatRequest.builder()
                .modelName(resolvedModel)
                .messages(convertMessages(request));

        // Offered so the model can see them; a reply that calls one fails the stream (onCompleteResponse).
        if (request.hasFunctions()) {
            List<ToolSpecification> toolSpecs = ToolConversionUtils.convertFunctionsToToolSpecs(request.functions());
            chatRequestBuilder.toolSpecifications(toolSpecs);
        }
        LLMSupport.applyCommonParameters(chatRequestBuilder, request);

        streamingModel.chat(
                chatRequestBuilder.build(),
                new StreamingChatResponseHandler() {
                    @Override
                    public void onPartialResponse(String partialResponse) {
                        if (partialResponse == null || partialResponse.isEmpty()) {
                            return;
                        }
                        sawPartial[0] = true;
                        handler.accept(
                                StreamingChunk.of(streamId, resolvedModel, partialResponse, idx[0]++));
                    }

                    @Override
                    public void onCompleteResponse(ChatResponse completeResponse) {
                        LLMException call = LLMSupport.streamedFunctionCall(
                                getProviderName(), resolvedModel, completeResponse);
                        if (call != null) {
                            future.completeExceptionally(call);
                            return;
                        }
                        String content = (completeResponse != null && completeResponse.aiMessage() != null)
                                ? completeResponse.aiMessage().text()
                                : "";
                        String finish = LLMSupport.finalChunkReason(completeResponse);
                        // Only when nothing was streamed: a response that produced no incremental
                        // events must still reach the handler, and one that did must not arrive
                        // a second time in full.
                        if (!sawPartial[0] && content != null && !content.isEmpty()) {
                            handler.accept(StreamingChunk.of(streamId, resolvedModel, content, idx[0]++));
                        }
                        handler.accept(StreamingChunk.of(streamId, resolvedModel, "", finish, idx[0]));
                        future.complete(null);
                    }

                    @Override
                    public void onError(Throwable error) {
                        future.completeExceptionally(
                                LLMSupport.wrap(getProviderName(), resolvedModel, error));
                    }
                }
        );
        return future;
    }

    @Override
    public CompletableFuture<List<String>> getAvailableModels() {
        return CompletableFuture.completedFuture(
            List.copyOf(CONTEXT_WINDOWS.keySet())
        );
    }

    @Override
    public String getProviderName() {
        return "Anthropic";
    }

    @Override
    public String getDefaultModel() { return DEFAULT_MODEL; }


    private List<ChatMessage> convertMessages(LLMRequest request) {
        return request.messages().stream()
                .map(msg -> (ChatMessage) switch (msg.role()) {
                    case SYSTEM -> SystemMessage.from(msg.content());
                    case USER -> UserMessage.from(msg.content());
                    case ASSISTANT -> msg.hasFunctionCalls()
                            ? AiMessage.from(msg.content(),
                                    ToolConversionUtils.convertFunctionCallsToToolExecutionRequests(
                                            msg.functionCalls()))
                            : AiMessage.from(msg.content());
                    case FUNCTION -> ToolConversionUtils
                            .convertFunctionResultToToolExecutionResultMessage(getProviderName(), msg);
                })
                .collect(Collectors.toList());
    }


    public static Builder builder() {
        return new Builder();
    }

    public static class Builder {
        private String apiKey;
        private String baseUrl;
        private String modelName = DEFAULT_MODEL;
        private Double temperature = 0.7;
        private Integer maxTokens = 4096;
        private Duration timeout = Duration.ofSeconds(60);
        private boolean logRequests = false;
        private boolean logResponses = false;

        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /** The model, by the id Anthropic gives it; default {@code "claude-sonnet-4-6"}. */
        public Builder modelName(String modelName) {
            this.modelName = modelName;
            return this;
        }


        public Builder temperature(Double temperature) {
            this.temperature = temperature;
            return this;
        }

        public Builder maxTokens(Integer maxTokens) {
            this.maxTokens = maxTokens;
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

        public AnthropicProvider build() {
            if (apiKey == null || apiKey.isBlank()) {
                throw new IllegalArgumentException("API key is required");
            }
            return new AnthropicProvider(this);
        }
    }
}
