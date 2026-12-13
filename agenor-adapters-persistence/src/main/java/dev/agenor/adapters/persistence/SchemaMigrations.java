package dev.agenor.adapters.persistence;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Map;

/**
 * Internal Flyway runner shared by the directory and HITL schema managers.
 * Not public API — not to be referenced from outside this module.
 *
 * <p>Each schema records itself in a history table of its own, so the directory, the HITL queue
 * and an application's own migrations can share one database. Up to 0.37.0 both schemas used
 * Flyway's default table, both have a {@code V1}, and whichever migrated second failed validation.
 *
 * <p>The baseline is chosen from the schema's own tables, not from whether the database is empty.
 * {@code baselineOnMigrate} at Flyway's default version 1 skips {@code V1} on any database that
 * holds some other table, which left {@code agenor_agents} missing with no error. So, when the
 * history table does not exist yet:
 * <ul>
 *   <li>the marker table exists → baseline {@code 1}: a database migrated by 0.37.0 or earlier,
 *       whose history is in the default table. Only {@code V1} existed then, so it is at
 *       {@code V1} at most, and any later version still runs;</li>
 *   <li>otherwise → baseline {@code 0}, and {@code V1} runs whatever else the database holds.</li>
 * </ul>
 * Once the history table exists the baseline plays no part.
 *
 * <p>Processes that start together on an empty database race for the history table. One creates
 * it; another, which looked a moment before and found none, then finds the schema no longer empty
 * and tries to baseline the table the first one is still filling, and Flyway refuses: "Unable to
 * baseline schema history table ... as it already exists, and is empty". When a migration fails
 * and the history table has appeared meanwhile, it runs once more, and Flyway's lock on the
 * table makes it wait for the other process.
 *
 * <p>The migrations live under {@code db/agenor/}. Up to 0.37.0 they were under
 * {@code db/migration/}, which Spring Boot's Flyway scans recursively by default, so an
 * application with Flyway of its own found Agenor's {@code V1}s next to its own and failed with
 * "more than one migration with version 1". Up to 0.42.0 an old location was moved to the new one
 * with a warning; it is now refused with an exception that names the new one, because Flyway
 * would resolve it to nothing and create no tables, without an error.
 *
 * @since 0.38.0
 */
public final class SchemaMigrations {

    private static final Logger log = LoggerFactory.getLogger(SchemaMigrations.class);

    /** Locations used up to 0.37.0, and where the same files are now. */
    private static final Map<String, String> MOVED_LOCATIONS = Map.of(
            "db/migration/agenor-directory", "classpath:db/agenor/directory",
            "db/migration/agenor-hitl", "classpath:db/agenor/hitl");

    private SchemaMigrations() {}

    /**
     * Applies the pending migrations at {@code location}, recording them in {@code historyTable}.
     *
     * @param dataSource   the database to migrate
     * @param location     the Flyway location holding this schema's migrations
     * @param historyTable this schema's own history table
     * @param markerTable  a table {@code V1} creates, whose presence means {@code V1} has run
     * @return the number of migrations executed
     */
    public static int migrate(DataSource dataSource, String location,
                              String historyTable, String markerTable) {
        requireCurrentLocation(location);
        var config = configure(dataSource, location, historyTable);
        boolean historyExisted = tableExists(dataSource, historyTable);
        if (!historyExisted) {
            var baseline = tableExists(dataSource, markerTable) ? "1" : "0";
            log.info("No {} yet; {} {} → baseline at version {}", historyTable, markerTable,
                    "1".equals(baseline) ? "exists" : "does not exist", baseline);
            config.baselineVersion(baseline);
        }
        try {
            return config.load().migrate().migrationsExecuted;
        } catch (FlywayException e) {
            if (historyExisted || !tableExists(dataSource, historyTable)) {
                throw e;
            }
            // Most likely another process created the history table while this one was looking
            // at the schema, and Flyway, finding the schema no longer empty, tried to baseline a
            // table that was not its own. Now that the table exists, Flyway's lock on it makes
            // this process wait for the other one. Any other failure fails again, and is thrown.
            log.info("{} appeared while this process was migrating ({}); migrating again",
                    historyTable, e.getMessage());
            return configure(dataSource, location, historyTable).load().migrate().migrationsExecuted;
        }
    }

    private static FluentConfiguration configure(DataSource dataSource, String location,
                                                 String historyTable) {
        return Flyway.configure()
                .dataSource(dataSource)
                .locations(location)
                .table(historyTable)
                .baselineOnMigrate(true);
    }

    /**
     * Refuses a location used up to 0.37.0, naming where its migrations are now; any other
     * location is accepted as it is.
     *
     * @param location the Flyway location a caller passed
     * @throws IllegalArgumentException if {@code location} is one of the old ones
     */
    static void requireCurrentLocation(String location) {
        var path = location.startsWith("classpath:")
                ? location.substring("classpath:".length()) : location;
        var moved = MOVED_LOCATIONS.get(path.replaceAll("^/+|/+$", ""));
        if (moved != null) {
            throw new IllegalArgumentException("Flyway location " + location + " moved to "
                    + moved + " in 0.38.0; pass the new one. Migrating from the old one would"
                    + " create no tables.");
        }
    }

    /** Looks in the connection's own schema, as Flyway does, under both identifier cases. */
    private static boolean tableExists(DataSource dataSource, String table) {
        try (var connection = dataSource.getConnection()) {
            var meta = connection.getMetaData();
            for (var name : new String[]{table, table.toUpperCase(Locale.ROOT)}) {
                try (var rs = meta.getTables(connection.getCatalog(), connection.getSchema(), name,
                        new String[]{"TABLE"})) {
                    if (rs.next()) {
                        return true;
                    }
                }
            }
            return false;
        } catch (SQLException e) {
            throw new IllegalStateException("Could not inspect the schema for " + table, e);
        }
    }
}
