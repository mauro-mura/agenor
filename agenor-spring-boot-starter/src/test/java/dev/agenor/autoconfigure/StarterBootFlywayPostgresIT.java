package dev.agenor.autoconfigure;

import dev.agenor.adapters.persistence.directory.JdbcAgentDirectory;
import dev.agenor.adapters.persistence.directory.JdbcDirectoryConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link AgenorBootFlywayCoexistenceTest}'s cases on PostgreSQL, one new database per test: an
 * application's own Spring Boot Flyway and Agenor's directory and HITL queue in one
 * {@code public} schema, started alone or after another process has migrated Agenor's tables.
 *
 * <p>Enable with: {@code mvn verify -Dintegration.tests.enabled=true -pl agenor-spring-boot-starter}
 */
@Testcontainers
@EnabledIfSystemProperty(named = "integration.tests.enabled", matches = "true")
@EnabledIfDockerAvailable
@DisplayName("Starter — Spring Boot's Flyway next to Agenor's on PostgreSQL")
class StarterBootFlywayPostgresIT {

    @Container
    static GenericContainer<?> postgres = new GenericContainer<>("postgres:16-alpine")
            .withExposedPorts(5432)
            .withEnv("POSTGRES_DB", "agenor_test")
            .withEnv("POSTGRES_USER", "agenor")
            .withEnv("POSTGRES_PASSWORD", "agenor_test")
            // The entrypoint runs a temporary server for initdb first; wait for the real one
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2))
            .withStartupTimeout(Duration.ofSeconds(60));

    private static final AtomicInteger DATABASES = new AtomicInteger();

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class,
                    FlywayAutoConfiguration.class, AgenorAutoConfiguration.class));

    @Test
    @DisplayName("with Boot's defaults the application starts and every schema is migrated")
    void startsWithBootDefaults() {
        runner.withPropertyValues(sharedDatabase(freshDatabase()))
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertMigrated(ctx.getBean(DataSource.class));
                });
    }

    @Test
    @DisplayName("Agenor's tables made by another process first: Boot's defaults refuse the schema")
    void anotherProcessFirstWithBootDefaults() {
        var url = freshDatabase();
        migrateDirectoryFromAnotherProcess(url);

        runner.withPropertyValues(sharedDatabase(url))
                .run(ctx -> assertThat(ctx).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("no schema history table"));
    }

    @Test
    @DisplayName("Agenor's tables made by another process first: a baseline at 0 runs the app's V1")
    void anotherProcessFirstWithBaselineAtZero() {
        var url = freshDatabase();
        migrateDirectoryFromAnotherProcess(url);

        // The settings docs/spring-boot-starter.md gives for processes sharing a database
        runner.withPropertyValues(sharedDatabase(url))
                .withPropertyValues("spring.flyway.baseline-on-migrate=true",
                        "spring.flyway.baseline-version=0")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertMigrated(ctx.getBean(DataSource.class));
                });
    }

    /** Creates an empty database no other test uses, and returns its URL. */
    private static String freshDatabase() {
        var base = "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432) + "/";
        var name = "boot_flyway_" + DATABASES.incrementAndGet();
        try (var c = DriverManager.getConnection(base + "agenor_test", "agenor", "agenor_test");
             var s = c.createStatement()) {
            s.execute("CREATE DATABASE " + name);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return base + name;
    }

    /** Boot's datasource and both Agenor schemas on one database. */
    private static String[] sharedDatabase(String url) {
        return new String[]{
                "spring.datasource.url=" + url,
                "spring.datasource.username=agenor",
                "spring.datasource.password=agenor_test",
                "agenor.directory.provider=jdbc",
                "agenor.directory.jdbc.url=" + url,
                "agenor.directory.jdbc.username=agenor",
                "agenor.directory.jdbc.password=agenor_test",
                "agenor.hitl.provider=jdbc"};
    }

    /** What a process with only Agenor on it does first, before this application's Flyway. */
    private static void migrateDirectoryFromAnotherProcess(String url) {
        JdbcAgentDirectory.create(JdbcDirectoryConfig.of(url, "agenor", "agenor_test")).close();
    }

    /** The application's table, Agenor's two, and one history table per schema. */
    private static void assertMigrated(DataSource dataSource) throws SQLException {
        for (var table : new String[]{"app_tickets", "flyway_schema_history",
                "agenor_agents", "agenor_directory_schema_history",
                "agenor_hitl_requests", "agenor_hitl_schema_history"}) {
            assertThat(tableExists(dataSource, table)).as("table %s", table).isTrue();
        }
    }

    private static boolean tableExists(DataSource dataSource, String table) throws SQLException {
        try (var connection = dataSource.getConnection();
             var rs = connection.getMetaData().getTables(null, "public", table,
                     new String[]{"TABLE"})) {
            return rs.next();
        }
    }
}
