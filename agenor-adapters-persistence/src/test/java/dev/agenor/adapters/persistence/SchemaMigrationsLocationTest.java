package dev.agenor.adapters.persistence;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The migration locations used up to 0.37.0, under {@code db/migration}, are refused with the
 * location that replaced them: Flyway would resolve them to nothing. Anything else is accepted.
 */
@DisplayName("SchemaMigrations — locations moved in 0.38.0")
class SchemaMigrationsLocationTest {

    @Test
    @DisplayName("the old directory and HITL locations are refused, naming db/agenor")
    void oldLocationsRefused() {
        assertThatThrownBy(() -> SchemaMigrations.requireCurrentLocation(
                "classpath:db/migration/agenor-directory"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("classpath:db/agenor/directory");
        assertThatThrownBy(() -> SchemaMigrations.requireCurrentLocation(
                "classpath:db/migration/agenor-hitl"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("classpath:db/agenor/hitl");
    }

    @Test
    @DisplayName("without the classpath prefix, or with slashes around it, they are refused too")
    void oldLocationsRefusedInOtherSpellings() {
        assertThatThrownBy(() -> SchemaMigrations.requireCurrentLocation(
                "db/migration/agenor-directory"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SchemaMigrations.requireCurrentLocation(
                "classpath:/db/migration/agenor-hitl/"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("current and custom locations are accepted")
    void otherLocationsAccepted() {
        assertThatCode(() -> SchemaMigrations.requireCurrentLocation(
                "classpath:db/agenor/directory")).doesNotThrowAnyException();
        assertThatCode(() -> SchemaMigrations.requireCurrentLocation(
                "filesystem:/opt/migrations")).doesNotThrowAnyException();
    }
}
