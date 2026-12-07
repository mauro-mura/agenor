package dev.agenor.autoconfigure;

import dev.agenor.core.directory.AgentDirectory;
import dev.agenor.core.directory.AgentDiscovery;
import dev.agenor.core.directory.AgentPresence;
import dev.agenor.core.directory.AgentRegistry;
import dev.agenor.core.directory.AgentResolver;
import dev.agenor.core.hitl.ApprovalGate;
import dev.agenor.core.llm.LLMProvider;
import dev.agenor.core.memory.llm.ModelTokenLimits;
import dev.agenor.core.messaging.MessageDispatcher;
import dev.agenor.core.telemetry.AgenorTelemetry;
import dev.agenor.runtime.AgenorRuntime;
import dev.agenor.runtime.telemetry.InstrumentedLLMProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

/**
 * Spring Boot auto-configuration for Agenor.
 *
 * <p>Activated automatically when {@link AgenorRuntime} is on the classpath.
 * All beans are guarded by {@code @ConditionalOnMissingBean} — user-declared beans always win.
 *
 * <p>LLM provider beans are grouped in the inner {@link LlmConfiguration} class and are
 * only activated when {@code agenor-adapters} is on the classpath and
 * {@code agenor.llm.provider} is set to a non-{@code none} value.
 *
 * <p>Lifecycle is managed via {@link SmartLifecycle} so that {@code start()} and {@code stop()}
 * block until the underlying {@link java.util.concurrent.CompletableFuture} completes. This
 * guarantees that all agents are fully started before the Spring context signals readiness,
 * and fully stopped before the context closes.
 */
@AutoConfiguration
@ConditionalOnClass(AgenorRuntime.class)
@EnableConfigurationProperties(AgenorProperties.class)
public class AgenorAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AgenorAutoConfiguration.class);

    /**
     * Creates the {@link AgenorRuntime} bean from {@link AgenorProperties}.
     *
     * <p>If a user provides their own {@link LLMProvider} bean (either manually or via
     * {@link LlmConfiguration}), it is wired automatically via
     * {@link AgenorRuntime.Builder#service}. If no provider bean is present (the default when
     * {@code agenor.llm.provider=none}), the runtime starts without LLM support.
     *
     * <p>This is the only runtime factory. Optional backends — Redis messaging
     * ({@link RedisMessagingConfiguration}) and the JDBC directory
     * ({@link JdbcDirectoryConfiguration}) — each contribute their components through a
     * {@link RuntimeBuilderContributor}, so any combination of them ends up in the same
     * runtime. Whatever no backend replaces stays the runtime's in-memory default
     * ({@code InMemoryMessageDispatcher}, {@code InMemoryAgentDirectory}).
     *
     * <p>The runtime's components are exposed as individual capability beans by the methods
     * below so that application code can inject the narrowest interface it needs. To replace a
     * capability with a custom implementation, declare your own {@link AgenorRuntime} bean and
     * configure it via {@link AgenorRuntime.Builder} directly — user-declared beans always win
     * due to {@code @ConditionalOnMissingBean}.
     *
     * <p>Lifecycle is handled separately by {@link #AgenorRuntimeLifecycle}.
     */
    @SuppressWarnings("deprecation")
    @Bean
    @ConditionalOnMissingBean
    public AgenorRuntime AgenorRuntime(AgenorProperties props,
                                       ObjectProvider<LLMProvider> llmProvider,
                                       ObjectProvider<AgenorTelemetry> telemetry,
                                       ObjectProvider<ApprovalGate> approvalGate,
                                       ObjectProvider<RuntimeBuilderContributor> contributors) {
        AgenorRuntime.Builder builder = AgenorRuntime.builder()
                .withConfiguration(props.toAgenorConfiguration());

        llmProvider.ifAvailable(provider -> {
            log.debug("Wiring LLMProvider '{}' into AgenorRuntime", provider.getProviderName());
            builder.service(LLMProvider.class, provider);
        });
        builder.telemetry(telemetry.getIfAvailable(AgenorTelemetry::noop));
        approvalGate.ifAvailable(gate -> {
            log.debug("Wiring ApprovalGate '{}' into AgenorRuntime", gate.getClass().getSimpleName());
            builder.approvalGate(gate);
        });
        applyHeartbeatInterval(builder, props);
        contributors.orderedStream().forEach(contributor -> contributor.contribute(builder));

        log.debug("Building AgenorRuntime: runtime.name={}", props.runtime().name());
        return builder.build();
    }

    /**
     * Turns on the runtime's heartbeat driver when {@code agenor.directory.heartbeat-interval}
     * is set (ADR-028 D-3).
     *
     * <p>Applied to every runtime this class can build, not only the JDBC one: which backend
     * stores presence is a separate question from whether anything reports liveness into it.
     *
     * @param builder the runtime builder being assembled
     * @param props   configuration properties
     */
    private static void applyHeartbeatInterval(AgenorRuntime.Builder builder,
                                               AgenorProperties props) {
        var interval = props.directory().heartbeatInterval();
        if (interval != null) {
            log.debug("Enabling agent heartbeats every {}", interval);
            builder.heartbeatInterval(interval);
        }
    }

    // -------------------------------------------------------------------------
    // Capability beans derived from AgenorRuntime
    // -------------------------------------------------------------------------

    /**
     * Exposes the {@link MessageDispatcher} bean from the runtime.
     *
     * <p>Consumers that want to override messaging should declare their own
     * {@link MessageDispatcher} bean — the runtime will pick it up via the
     * {@link ObjectProvider} in {@link #AgenorRuntime}.
     *
     * @since 0.20.0
     */
    @Bean
    @ConditionalOnMissingBean
    public MessageDispatcher AgenorMessageDispatcher(AgenorRuntime agenorRuntime) {
        return agenorRuntime.getMessageDispatcher();
    }

    /**
     * Exposes the {@link AgentDirectory} bean from the runtime.
     *
     * @since 0.20.0
     */
    @Bean
    @ConditionalOnMissingBean(AgentDirectory.class)
    public AgentDirectory AgenorAgentDirectory(AgenorRuntime agenorRuntime) {
        return agenorRuntime.getAgentDirectory();
    }

    /**
     * Exposes the {@link AgentRegistry} capability bean.
     *
     * <p>Consumers that want a custom registry should declare their own
     * {@link AgentRegistry} bean and it will be wired into the runtime automatically.
     *
     * @since 0.20.0
     */
    @Bean
    @ConditionalOnMissingBean
    public AgentRegistry AgenorAgentRegistry(AgentDirectory agentDirectory) {
        return agentDirectory;
    }

    /**
     * Exposes the {@link AgentResolver} capability bean.
     *
     * @since 0.20.0
     */
    @Bean
    @ConditionalOnMissingBean
    public AgentResolver AgenorAgentResolver(AgentDirectory agentDirectory) {
        return agentDirectory;
    }

    /**
     * Exposes the {@link AgentDiscovery} capability bean.
     *
     * @since 0.20.0
     */
    @Bean
    @ConditionalOnMissingBean
    public AgentDiscovery AgenorAgentDiscovery(AgentDirectory agentDirectory) {
        return agentDirectory;
    }

    /**
     * Exposes the {@link AgentPresence} capability bean.
     *
     * @since 0.20.0
     */
    @Bean
    @ConditionalOnMissingBean
    public AgentPresence AgenorAgentPresence(AgentDirectory agentDirectory) {
        return agentDirectory;
    }

    /**
     * Manages the {@link AgenorRuntime} lifecycle within the Spring context.
     *
     * <p>Uses {@link SmartLifecycle} instead of {@code initMethod}/{@code destroyMethod}
     * because {@link AgenorRuntime#start()} and {@link AgenorRuntime#stop()} return
     * {@link java.util.concurrent.CompletableFuture}. Calling {@code .join()} here ensures
     * the context does not proceed until all agents are fully started / stopped.
     *
     * <p>Phase {@code Integer.MAX_VALUE - 1} ensures the runtime starts after all other
     * infrastructure beans (data sources, messaging, etc.) and stops before them.
     */
    @Bean
    @ConditionalOnMissingBean(name = "AgenorRuntimeLifecycle")
    public SmartLifecycle AgenorRuntimeLifecycle(AgenorRuntime agenorRuntime) {
        return new SmartLifecycle() {

            private volatile boolean running = false;

            @Override
            public void start() {
                log.info("Starting AgenorRuntime...");
                agenorRuntime.start().join();
                running = true;
                log.info("AgenorRuntime started");
            }

            @Override
            public void stop() {
                log.info("Stopping AgenorRuntime...");
                agenorRuntime.stop().join();
                running = false;
                log.info("AgenorRuntime stopped");
            }

            @Override
            public boolean isRunning() {
                return running;
            }

            @Override
            public boolean isPauseable() {
                return false;
            }

            @Override
            public int getPhase() {
                return Integer.MAX_VALUE - 1;
            }
        };
    }

    // -------------------------------------------------------------------------
    // Telemetry bean — active only when OTel + agenor-adapters are on the classpath
    // -------------------------------------------------------------------------

    /**
     * Produces a {@link AgenorTelemetry} bean when OpenTelemetry is on the classpath
     * and {@code agenor.telemetry.enabled=true} (the default).
     *
     * <p>When the exporter is {@code "none"} (the out-of-the-box default) or when the
     * user supplies their own {@code AgenorTelemetry} bean, this configuration is skipped.
     *
     * @since 0.19.0
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "dev.agenor.adapters.telemetry.OtelTelemetryFactory")
    @ConditionalOnProperty(prefix = "agenor.telemetry", name = "enabled",
            havingValue = "true", matchIfMissing = true)
    static class TelemetryConfiguration {

        @Bean
        @ConditionalOnMissingBean(AgenorTelemetry.class)
        public AgenorTelemetry AgenorTelemetry(AgenorProperties props) {
            AgenorProperties.Telemetry t = props.telemetry();
            if ("none".equalsIgnoreCase(t.exporter())) {
                return AgenorTelemetry.noop();
            }
            var builder = dev.agenor.adapters.telemetry.OtelTelemetryFactory.builder()
                    .serviceName(t.serviceName())
                    .exporter(t.exporter());
            if (t.endpoint() != null && !t.endpoint().isBlank()) {
                builder.endpoint(t.endpoint());
            }
            return builder.build();
        }
    }

    // -------------------------------------------------------------------------
    // LLM provider beans — active only when agenor-adapters is on the classpath
    // -------------------------------------------------------------------------

    /**
     * Inner configuration activated only when {@code agenor-adapters} is present.
     * Each bean is additionally guarded by {@code @ConditionalOnProperty} matching
     * the specific provider name and by {@code @ConditionalOnMissingBean} so that
     * a user-provided {@link LLMProvider} always wins.
     *
     * <p>With telemetry on, each provider is returned wrapped in {@link InstrumentedLLMProvider},
     * so every call emits an {@code llm.chat} span whoever makes it: an {@code LLMAgent}, a
     * {@code BaseAgent}, or application code. Wrapping at registration reached only a provider
     * handed to {@code LLMAgent.setLLMProvider}, which agents that keep their own do not call
     * (issue #5). A provider the application declares is not wrapped: that would change the
     * bean's type under anyone injecting it by class, so whoever declares it wraps it.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "dev.agenor.adapters.llm.LLMProviderFactory")
    static class LlmConfiguration {

        // One name per default, not a string repeated at each call site. Deliberately not
        // OpenAIProvider.getDefaultModel() / AnthropicProvider.getDefaultModel(): those return
        // "gpt-4o" and "claude-sonnet-4-6", and matching them would silently move a Spring Boot
        // user from the smaller, cheaper model this starter has always defaulted to onto a
        // larger, pricier one nobody asked to change.
        // The Anthropic default is a dated id on purpose: claude-3-haiku-20240307 answered 404 on
        // 2026-10-07, and was replaced by the dated id of its successor.
        private static final String DEFAULT_OPENAI_MODEL = "gpt-4o-mini";
        private static final String DEFAULT_ANTHROPIC_MODEL = "claude-haiku-4-5-20251001";
        private static final String DEFAULT_OLLAMA_MODEL = "llama3.2";
        private static final String DEFAULT_OLLAMA_BASE_URL = "http://localhost:11434";

        // The adapters register only their own default's context window, so the starter
        // registers its own; a default that changes changes its window on the line beside it.
        // Any other model gets ModelTokenLimits.DEFAULT_LIMIT, with a warning, until the
        // application registers it.
        static {
            ModelTokenLimits.register(DEFAULT_OPENAI_MODEL, 128_000);
            ModelTokenLimits.register(DEFAULT_ANTHROPIC_MODEL, 200_000);
            ModelTokenLimits.register(DEFAULT_OLLAMA_MODEL, 128_000);
        }

        @Bean
        @ConditionalOnMissingBean(LLMProvider.class)
        @ConditionalOnProperty(prefix = "agenor.llm", name = "provider", havingValue = "openai")
        public LLMProvider openAiLlmProvider(AgenorProperties props,
                ObjectProvider<AgenorTelemetry> telemetry) {
            AgenorProperties.Llm llm = props.llm();
            requireApiKey(llm, "openai");
            String model = effectiveModel(llm, DEFAULT_OPENAI_MODEL);
            log.info("Creating OpenAI LLMProvider (model={})", model);
            var builder = dev.agenor.adapters.llm.LLMProviderFactory.openai()
                    .apiKey(llm.apiKey())
                    .modelName(model);
            applyBaseUrl(builder, llm);
            return traced(builder.build(), telemetry);
        }

        @Bean
        @ConditionalOnMissingBean(LLMProvider.class)
        @ConditionalOnProperty(prefix = "agenor.llm", name = "provider", havingValue = "anthropic")
        public LLMProvider anthropicLlmProvider(AgenorProperties props,
                ObjectProvider<AgenorTelemetry> telemetry) {
            AgenorProperties.Llm llm = props.llm();
            requireApiKey(llm, "anthropic");
            String model = effectiveModel(llm, DEFAULT_ANTHROPIC_MODEL);
            log.info("Creating Anthropic LLMProvider (model={})", model);
            return traced(dev.agenor.adapters.llm.LLMProviderFactory.anthropic()
                    .apiKey(llm.apiKey())
                    .modelName(model)
                    .build(), telemetry);
        }

        @Bean
        @ConditionalOnMissingBean(LLMProvider.class)
        @ConditionalOnProperty(prefix = "agenor.llm", name = "provider", havingValue = "ollama")
        public LLMProvider ollamaLlmProvider(AgenorProperties props,
                ObjectProvider<AgenorTelemetry> telemetry) {
            AgenorProperties.Llm llm = props.llm();
            String baseUrl = llm.baseUrl() != null ? llm.baseUrl() : DEFAULT_OLLAMA_BASE_URL;
            String model = effectiveModel(llm, DEFAULT_OLLAMA_MODEL);
            log.info("Creating Ollama LLMProvider (baseUrl={}, model={})", baseUrl, model);
            return traced(dev.agenor.adapters.llm.LLMProviderFactory.ollama()
                    .baseUrl(baseUrl)
                    .modelName(model)
                    .build(), telemetry);
        }

        /**
         * Applies {@code agenor.llm.base-url} to an OpenAI-compatible builder, for an
         * OpenAI-compatible endpoint that is not OpenAI itself — Groq, for one, already works
         * this way in code ({@code LLMConfig.java}); this is the same recipe reachable from
         * Spring configuration, without a new adapter or provider enum entry.
         */
        private static void applyBaseUrl(
                dev.agenor.adapters.llm.openai.OpenAIProvider.Builder builder,
                AgenorProperties.Llm llm) {
            if (llm.baseUrl() != null && !llm.baseUrl().isBlank()) {
                builder.baseUrl(llm.baseUrl());
            }
        }

        /**
         * Wraps {@code provider} in {@link InstrumentedLLMProvider} unless telemetry is off, in
         * which case the bean stays the provider itself, as it was before telemetry reached it.
         */
        private static LLMProvider traced(LLMProvider provider,
                ObjectProvider<AgenorTelemetry> telemetry) {
            AgenorTelemetry t = telemetry.getIfAvailable(AgenorTelemetry::noop);
            return t == AgenorTelemetry.noop()
                    ? provider
                    : new InstrumentedLLMProvider(provider, t);
        }

        private static String effectiveModel(AgenorProperties.Llm llm, String defaultModel) {
            return llm.model() != null && !llm.model().isBlank() ? llm.model() : defaultModel;
        }

        private static void requireApiKey(AgenorProperties.Llm llm, String provider) {
            if (llm.apiKey() == null || llm.apiKey().isBlank()) {
                throw new IllegalStateException(
                        "agenor.llm.api-key must be set when agenor.llm.provider=" + provider);
            }
        }

        private static final Logger log =
                LoggerFactory.getLogger(LlmConfiguration.class);
    }

    /**
     * Fail-fast guard: if the user configured a non-{@code none} provider but
     * {@code agenor-adapters} is missing from the classpath, throw a clear error
     * at context startup rather than silently starting without LLM support.
     */
    // -------------------------------------------------------------------------
    // Actuator health indicator — active only when actuator is on the classpath
    // -------------------------------------------------------------------------

    /**
     * Registers {@link AgenorHealthIndicator} when {@code spring-boot-starter-actuator}
     * is present and a {@link AgenorRuntime} bean exists in the context.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.health.contributor.HealthIndicator")
    static class ActuatorConfiguration {

        /**
         * Backs off for a bean of this name or this class, and not for any
         * {@code HealthIndicator}: going by the return type, an application's indicator for its
         * own concerns removed this one, and with it every report on the runtime and the broker.
         */
        @Bean
        @ConditionalOnMissingBean(value = AgenorHealthIndicator.class, name = "AgenorHealthIndicator")
        org.springframework.boot.health.contributor.HealthIndicator AgenorHealthIndicator(
                AgenorRuntime agenorRuntime,
                ObjectProvider<BrokerProbe> brokerProbe) {
            return new AgenorHealthIndicator(agenorRuntime, brokerProbe.getIfAvailable());
        }
    }

    // -------------------------------------------------------------------------
    // Redis messaging beans — active only when Lettuce is on the classpath
    // -------------------------------------------------------------------------

    /**
     * Creates a {@link dev.agenor.adapters.messaging.redis.RedisMessagingFactory} and
     * exposes a Redis-backed {@link MessageDispatcher} bean when:
     * <ul>
     *   <li>{@code io.lettuce.core.RedisClient} is on the classpath</li>
     *   <li>{@code agenor.messaging.provider=redis} is configured</li>
     * </ul>
     *
     * <p>The {@link MessageDispatcher} bean reaches the {@link #AgenorRuntime} bean through a
     * {@link RuntimeBuilderContributor}, so the runtime uses Redis Streams for all agent
     * messaging — alongside a JDBC directory when one is configured too.
     *
     * <p>The factory is closed automatically on context shutdown via {@code destroyMethod}.
     *
     * @since 0.21.0
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "io.lettuce.core.RedisClient")
    @ConditionalOnProperty(prefix = "agenor.messaging", name = "provider", havingValue = "redis")
    static class RedisMessagingConfiguration {

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean
        public dev.agenor.adapters.messaging.redis.RedisMessagingFactory redisMessagingFactory(
                AgenorProperties props,
                ObjectProvider<AgenorTelemetry> telemetry) {
            var redis = props.messaging().redis();
            return dev.agenor.adapters.messaging.redis.RedisMessagingFactory.builder()
                    .uri(redis != null ? redis.uri() : "redis://localhost:6379")
                    .nodeId(redis != null ? redis.nodeId() : null)
                    .consumerGroupPrefix(redis != null ? redis.consumerGroupPrefix() : "agenor")
                    .readBlockTimeoutMs(redis != null ? redis.readBlockTimeoutMs() : 2000L)
                    .maxStreamLength(redis != null ? redis.maxStreamLength() : 100_000)
                    .pendingEntriesTimeoutMs(redis != null ? redis.pendingEntriesTimeoutMs() : 30_000L)
                    .maxDeliveryAttempts(redis != null ? redis.maxDeliveryAttempts() : 3)
                    .telemetry(telemetry.getIfAvailable(AgenorTelemetry::noop))
                    .build();
        }

        /**
         * Lets {@link AgenorHealthIndicator} report a broker it cannot reach, in the one component
         * that already reports the node.
         */
        @Bean
        BrokerProbe redisBrokerProbe(dev.agenor.adapters.messaging.redis.RedisMessagingFactory factory) {
            return new BrokerProbe("redis", factory::isBrokerReachable);
        }

        /**
         * Exposes the Redis-backed {@link MessageDispatcher} bean.
         *
         * <p>The {@link AgentResolver} is supplied lazily so that this bean can be
         * created before {@link AgenorRuntime} (which provides the resolver) without
         * causing a circular dependency. The resolver is only fetched at the moment
         * {@code sendTo()} is called, by which time the runtime has started.
         */
        @Bean
        @ConditionalOnMissingBean(MessageDispatcher.class)
        public MessageDispatcher redisMessageDispatcher(
                dev.agenor.adapters.messaging.redis.RedisMessagingFactory factory,
                ObjectProvider<AgentResolver> agentResolver) {
            return factory.messageDispatcher(agentResolver::getIfAvailable);
        }

        /**
         * Hands the Redis {@link MessageDispatcher} to the runtime, which then stamps the
         * dispatcher's node endpoint on every agent it registers, and the factory's dead-letter
         * stream with it.
         *
         * <p>The runtime's {@code getDeadLetterQueue()}, which the console's
         * {@code /api/deadletters} reads, must be the queue the transport writes. Up to 0.42.0
         * only the dispatcher was handed over: the runtime kept an empty in-memory buffer of its
         * own, and what Redis dead-lettered was in a stream no runtime API returned.
         *
         * <p>No cycle: {@code redisMessageDispatcher} depends only on
         * {@code RedisMessagingFactory} and a lazy {@code ObjectProvider<AgentResolver>}
         * (resolved at {@code sendTo()} call time, never at construction time).
         */
        @Bean
        RuntimeBuilderContributor redisRuntimeContributor(
                MessageDispatcher redisMessageDispatcher,
                dev.agenor.adapters.messaging.redis.RedisMessagingFactory factory) {
            return builder -> {
                log.debug("Wiring Redis MessageDispatcher and dead-letter stream into AgenorRuntime");
                builder.messageDispatcher(redisMessageDispatcher);
                builder.deadLetterQueue(factory.deadLetterQueue());
            };
        }
    }

    // -------------------------------------------------------------------------
    // JDBC agent directory — active only when agenor-adapters-persistence is on the classpath
    // -------------------------------------------------------------------------

    /**
     * Creates a JDBC-backed {@link dev.agenor.core.directory.AgentDirectory} when:
     * <ul>
     *   <li>{@code dev.agenor.adapters.persistence.directory.JdbcAgentDirectory} is on the classpath</li>
     *   <li>{@code agenor.directory.provider=jdbc} is configured</li>
     * </ul>
     *
     * <p>The factory bean holds the HikariCP pool and is closed automatically on context
     * shutdown via {@code destroyMethod}. The JDBC capability beans ({@code AgentRegistry},
     * {@code AgentDiscovery}, {@code AgentResolver}) are wired into the runtime using the
     * per-capability builder setters. Presence joins them only when
     * {@code agenor.directory.presence=jdbc} is set as well; otherwise it stays in-memory,
     * so choosing a JDBC directory never silently starts writing on every heartbeat.
     *
     * @since 0.22.0
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "dev.agenor.adapters.persistence.directory.JdbcAgentDirectory")
    @ConditionalOnProperty(prefix = "agenor.directory", name = "provider", havingValue = "jdbc")
    static class JdbcDirectoryConfiguration {

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean
        // Migrates on creation: wait for the application's own Flyway, which refuses a schema
        // that already holds tables when it has no history of its own
        @DependsOnDatabaseInitialization
        public dev.agenor.adapters.persistence.directory.JdbcAgentDirectory jdbcAgentDirectory(
                AgenorProperties props,
                ObjectProvider<AgenorTelemetry> telemetry) {
            var jdbc = props.directory().jdbc();
            if (jdbc == null || jdbc.url() == null || jdbc.url().isBlank()) {
                throw new IllegalStateException(
                        "agenor.directory.provider=jdbc requires agenor.directory.jdbc.url to be set");
            }
            var config = new dev.agenor.adapters.persistence.directory.JdbcDirectoryConfig(
                    jdbc.url(), jdbc.username(), jdbc.password(), jdbc.poolSize(),
                    "classpath:db/agenor/directory");
            log.debug("Creating JdbcAgentDirectory (url={})", jdbc.url());
            return dev.agenor.adapters.persistence.directory.JdbcAgentDirectory.create(
                    config, telemetry.getIfAvailable(AgenorTelemetry::noop));
        }

        /**
         * The JDBC capability beans below are {@link Primary}, and must stay that way.
         *
         * <p>{@link #AgenorAgentDirectory} exposes the runtime's directory, and
         * {@code AgentDirectory} extends all four capability interfaces — so it answers to
         * {@code AgentRegistry} as well. With a second registry bean present, every injection
         * by capability type has two candidates, and the runtime contributor below cannot be
         * constructed at all: the context fails to refresh with
         * {@code NoUniqueBeanDefinitionException}. Marking the JDBC beans primary settles it
         * in favour of the backend the user actually asked for.
         *
         * @param dir the JDBC directory owning the connection pool
         * @return the JDBC registry capability
         */
        @Bean
        @Primary
        @ConditionalOnMissingBean
        public dev.agenor.core.directory.AgentRegistry jdbcAgentRegistry(
                dev.agenor.adapters.persistence.directory.JdbcAgentDirectory dir) {
            return dir.registry();
        }

        @Bean
        @Primary
        @ConditionalOnMissingBean
        public dev.agenor.core.directory.AgentDiscovery jdbcAgentDiscovery(
                dev.agenor.adapters.persistence.directory.JdbcAgentDirectory dir) {
            return dir.discovery();
        }

        @Bean
        @Primary
        @ConditionalOnMissingBean
        public dev.agenor.core.directory.AgentResolver jdbcAgentResolver(
                dev.agenor.adapters.persistence.directory.JdbcAgentDirectory dir) {
            return dir.resolver();
        }

        /**
         * Creates the JDBC presence capability when {@code agenor.directory.presence=jdbc}
         * (ADR-028 Phase A). Opt-in separately from {@code provider}: presence is written on
         * every heartbeat, so nobody should acquire that write volume by choosing a JDBC
         * directory alone.
         *
         * <p>The bean's declared type is the implementation rather than
         * {@link dev.agenor.core.directory.AgentPresence}. The runtime factory below looks it
         * up through an {@link ObjectProvider}, and the framework-level {@code AgentPresence}
         * bean is derived from the runtime — asking for the interface there would let that
         * bean satisfy the lookup and close a cycle through the runtime being built.
         *
         * @param props configuration properties
         * @param dir   the JDBC directory owning the connection pool
         * @return the JDBC presence view with the effective staleness window
         */
        @Bean
        @Primary
        @ConditionalOnMissingBean
        @ConditionalOnProperty(prefix = "agenor.directory", name = "presence", havingValue = "jdbc")
        public dev.agenor.adapters.persistence.directory.JdbcAgentPresence jdbcAgentPresence(
                AgenorProperties props,
                dev.agenor.adapters.persistence.directory.JdbcAgentDirectory dir) {
            var window = stalenessWindow(props.directory());
            log.debug("Creating JdbcAgentPresence (stalenessWindow={})", window);
            return dir.presence(window);
        }

        /**
         * Decides how long an agent may go unseen before its status reads {@code UNKNOWN}.
         *
         * <p>An explicit {@code staleness-window} wins. Otherwise the window follows the
         * heartbeat interval at three times its length, which tolerates two missed beats.
         *
         * <p>When nothing is configured to heartbeat, the window is <em>unbounded</em>. A
         * bounded window with no driver behind it is a silent failure: every agent reads
         * {@code UNKNOWN} one window after start-up on a perfectly healthy cluster, and
         * nothing in the logs says why. Unbounded instead reports what the registry last
         * wrote, which is exactly what the in-memory backend has always done — enabling JDBC
         * presence alone changes storage, not semantics.
         *
         * @param directory the directory properties
         * @return the window to give {@code JdbcAgentPresence}; never null
         */
        private static java.time.Duration stalenessWindow(AgenorProperties.Directory directory) {
            if (directory.stalenessWindow() != null) {
                return directory.stalenessWindow();
            }
            var interval = directory.heartbeatInterval();
            return interval != null
                    ? interval.multipliedBy(3)
                    : dev.agenor.adapters.persistence.directory.JdbcAgentPresence
                            .UNBOUNDED_STALENESS_WINDOW;
        }

        /**
         * Hands the JDBC directory capabilities to the runtime.
         *
         * <p>Registry, discovery, and resolver are backed by the JDBC store. Presence joins
         * them only when {@code agenor.directory.presence=jdbc}; otherwise it stays in-memory.
         */
        @Bean
        RuntimeBuilderContributor jdbcDirectoryRuntimeContributor(
                dev.agenor.core.directory.AgentRegistry agentRegistry,
                dev.agenor.core.directory.AgentDiscovery agentDiscovery,
                dev.agenor.core.directory.AgentResolver agentResolver,
                ObjectProvider<dev.agenor.adapters.persistence.directory.JdbcAgentPresence>
                        jdbcAgentPresence) {
            return builder -> {
                log.debug("Wiring JDBC directory capabilities into AgenorRuntime");
                builder.agentRegistry(agentRegistry)
                        .agentDiscovery(agentDiscovery)
                        .agentResolver(agentResolver);
                jdbcAgentPresence.ifAvailable(builder::agentPresence);
            };
        }
    }

    // -------------------------------------------------------------------------
    // JDBC HITL approval queue — active only when agenor-adapters-persistence is on the classpath
    // -------------------------------------------------------------------------

    /**
     * Creates a JDBC-backed {@link ApprovalGate} when:
     * <ul>
     *   <li>{@code dev.agenor.adapters.persistence.hitl.JdbcApprovalGate} is on the classpath</li>
     *   <li>{@code agenor.hitl.provider=jdbc} is configured</li>
     * </ul>
     *
     * <p>The gate is closed automatically on context shutdown via {@code destroyMethod}.
     * It reuses the JDBC URL from {@code agenor.directory.jdbc} when
     * {@code agenor.hitl.jdbc.url} is not explicitly set.
     *
     * <p>The gate is exposed as an {@link ApprovalGate} bean and wired into the runtime
     * via the {@link #AgenorRuntime} factory method (which accepts an
     * {@link ObjectProvider}{@code <ApprovalGate>}). No dedicated runtime override bean
     * is needed here — the default runtime picks up the gate automatically.
     *
     * @since 0.23.0
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "dev.agenor.adapters.persistence.hitl.JdbcApprovalGate")
    @ConditionalOnProperty(prefix = "agenor.hitl", name = "provider", havingValue = "jdbc")
    static class JdbcHitlConfiguration {

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean(ApprovalGate.class)
        // Migrates on creation: wait for the application's own Flyway, which refuses a schema
        // that already holds tables when it has no history of its own
        @DependsOnDatabaseInitialization
        public dev.agenor.adapters.persistence.hitl.JdbcApprovalGate jdbcApprovalGate(
                AgenorProperties props) {
            String url = resolveHitlUrl(props);
            if (url == null || url.isBlank()) {
                throw new IllegalStateException(
                        "agenor.hitl.provider=jdbc requires a JDBC URL. "
                        + "Set agenor.hitl.jdbc.url or agenor.directory.jdbc.url.");
            }
            String username = resolveHitlUsername(props);
            String password  = resolveHitlPassword(props);
            int poolSize     = resolveHitlPoolSize(props);

            var config = new dev.agenor.adapters.persistence.directory.JdbcDirectoryConfig(
                    url, username, password, poolSize,
                    "classpath:db/agenor/hitl");
            log.debug("Creating JdbcApprovalGate (url={})", url);

            var dataSource = createHitlDataSource(config);
            new dev.agenor.adapters.persistence.hitl.HitlSchemaManager(
                    dataSource, "classpath:db/agenor/hitl").migrate();

            var gate = new dev.agenor.adapters.persistence.hitl.JdbcApprovalGate(dataSource, url);
            gate.recoverExpired();
            return gate;
        }

        private static String resolveHitlUrl(AgenorProperties props) {
            var hitlJdbc = props.hitl().jdbc();
            if (hitlJdbc != null && hitlJdbc.url() != null && !hitlJdbc.url().isBlank()) {
                return hitlJdbc.url();
            }
            var dirJdbc = props.directory().jdbc();
            return dirJdbc != null ? dirJdbc.url() : null;
        }

        private static String resolveHitlUsername(AgenorProperties props) {
            var hitlJdbc = props.hitl().jdbc();
            if (hitlJdbc != null && hitlJdbc.username() != null && !hitlJdbc.username().isBlank()) {
                return hitlJdbc.username();
            }
            var dirJdbc = props.directory().jdbc();
            return dirJdbc != null ? dirJdbc.username() : "";
        }

        private static String resolveHitlPassword(AgenorProperties props) {
            var hitlJdbc = props.hitl().jdbc();
            if (hitlJdbc != null && hitlJdbc.password() != null && !hitlJdbc.password().isBlank()) {
                return hitlJdbc.password();
            }
            var dirJdbc = props.directory().jdbc();
            return dirJdbc != null ? dirJdbc.password() : "";
        }

        private static int resolveHitlPoolSize(AgenorProperties props) {
            var hitlJdbc = props.hitl().jdbc();
            return hitlJdbc != null ? hitlJdbc.poolSize() : 5;
        }

        private static javax.sql.DataSource createHitlDataSource(
                dev.agenor.adapters.persistence.directory.JdbcDirectoryConfig config) {
            var hikari = new com.zaxxer.hikari.HikariConfig();
            hikari.setJdbcUrl(config.jdbcUrl());
            hikari.setUsername(config.username());
            hikari.setPassword(config.password());
            hikari.setMaximumPoolSize(config.maximumPoolSize());
            hikari.setPoolName("agenor-hitl-pool");
            return new com.zaxxer.hikari.HikariDataSource(hikari);
        }

        private static final Logger log =
                LoggerFactory.getLogger(JdbcHitlConfiguration.class);
    }

    /**
     * Fail-fast guard: active only when {@code agenor-adapters} is absent. The bean
     * method throws if {@code agenor.llm.provider} is set to anything other than {@code none},
     * producing a clear error at context startup rather than silently starting without LLM.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnMissingClass("dev.agenor.adapters.llm.LLMProviderFactory")
    static class LlmMissingAdaptersGuard {

        @Bean
        public String AgenorLlmAdaptersMissingGuard(AgenorProperties props) {
            String provider = props.llm().provider();
            if (!"none".equalsIgnoreCase(provider)) {
                throw new IllegalStateException(
                        "agenor.llm.provider=" + provider
                        + " requires 'agenor-adapters' on the classpath. "
                        + "Add <dependency><groupId>dev.agenor</groupId>"
                        + "<artifactId>agenor-adapters</artifactId></dependency> to your pom.xml.");
            }
            return "llm-adapters-guard-noop";
        }
    }

    /**
     * Fail-fast guard: active only when Lettuce is absent. The bean method throws if
     * {@code agenor.messaging.provider=redis}: without it the Redis configuration was skipped and
     * the runtime kept the in-memory dispatcher, so every node started alone with no error.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnMissingClass("io.lettuce.core.RedisClient")
    static class RedisMissingLettuceGuard {

        @Bean
        public String AgenorRedisLettuceMissingGuard(AgenorProperties props) {
            if ("redis".equalsIgnoreCase(props.messaging().provider())) {
                throw new IllegalStateException(
                        "agenor.messaging.provider=redis requires 'lettuce-core' on the classpath. "
                        + "Add <dependency><groupId>io.lettuce</groupId>"
                        + "<artifactId>lettuce-core</artifactId></dependency> to your pom.xml,"
                        + " at the version in docs/adapters/redis.md.");
            }
            return "redis-lettuce-guard-noop";
        }
    }

    /**
     * Fail-fast guard: active only when {@code agenor-adapters-persistence} is absent. The bean
     * method throws if the directory or the HITL queue is set to {@code jdbc}: without it each
     * stayed in memory with no error, and nothing survived a restart.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnMissingClass("dev.agenor.adapters.persistence.directory.JdbcAgentDirectory")
    static class JdbcMissingPersistenceGuard {

        @Bean
        public String AgenorJdbcPersistenceMissingGuard(AgenorProperties props) {
            var configured = new java.util.ArrayList<String>();
            if ("jdbc".equalsIgnoreCase(props.directory().provider())) {
                configured.add("agenor.directory.provider=jdbc");
            }
            if ("jdbc".equalsIgnoreCase(props.hitl().provider())) {
                configured.add("agenor.hitl.provider=jdbc");
            }
            if (!configured.isEmpty()) {
                throw new IllegalStateException(
                        String.join(" and ", configured)
                        + " requires 'agenor-adapters-persistence' on the classpath. "
                        + "Add <dependency><groupId>dev.agenor</groupId>"
                        + "<artifactId>agenor-adapters-persistence</artifactId></dependency> to your pom.xml.");
            }
            return "jdbc-persistence-guard-noop";
        }
    }

    /**
     * Fail-fast guard: active only when {@code agenor-adapters} is absent. The bean method throws
     * if telemetry is enabled with an exporter other than {@code none}: without it the telemetry
     * configuration was skipped and no span was exported, with no error.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnMissingClass("dev.agenor.adapters.telemetry.OtelTelemetryFactory")
    static class TelemetryMissingAdaptersGuard {

        @Bean
        public String AgenorTelemetryAdaptersMissingGuard(AgenorProperties props) {
            var t = props.telemetry();
            if (t.enabled() && !"none".equalsIgnoreCase(t.exporter())) {
                throw new IllegalStateException(
                        "agenor.telemetry.exporter=" + t.exporter()
                        + " requires 'agenor-adapters' and the OpenTelemetry SDK on the classpath."
                        + " See docs/observability.md for the dependencies and their versions.");
            }
            return "telemetry-adapters-guard-noop";
        }
    }

    /**
     * Fail-fast guard: active only when {@code agenor-runtime-scanning} is absent from the
     * classpath — which happens only when a consumer explicitly excludes it (the starter
     * declares it as a mandatory, non-optional dependency; see the starter's {@code pom.xml}
     * for the native-image exclusion). The bean method throws if any of
     * {@code agenor.agents.base-package}, {@code agenor.agents.scan-packages}, or
     * {@code agenor.agents.scan-paths} is set, since classpath discovery cannot work without
     * this module. A consumer who excluded it without using discovery must see no error.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnMissingClass("dev.agenor.runtime.discovery.DefaultAgentDiscoveryEngine")
    static class ScanningMissingGuard {

        @Bean
        public String AgenorScanningMissingGuard(AgenorProperties props) {
            AgenorProperties.Agents agents = props.agents();
            boolean discoveryRequested = agents.basePackage() != null
                    || !agents.scanPackages().isEmpty()
                    || !agents.scanPaths().isEmpty();
            if (discoveryRequested) {
                throw new IllegalStateException(
                        "agenor.agents.base-package / scan-packages / scan-paths is set but "
                        + "'agenor-runtime-scanning' was excluded from the classpath. "
                        + "Remove the exclusion, or add "
                        + "<dependency><groupId>dev.agenor</groupId>"
                        + "<artifactId>agenor-runtime-scanning</artifactId></dependency> "
                        + "to your pom.xml.");
            }
            return "scanning-guard-noop";
        }
    }
}
