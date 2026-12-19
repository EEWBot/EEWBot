package net.teamfruit.eewbot.gateway;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class InFlightTelegramClaimsTest {

    private final Set<String> committed = new HashSet<>();
    private final InFlightTelegramClaims<String> claims = new InFlightTelegramClaims<>(this.committed::contains);

    @Test
    void duplicateWhileInFlightIsParkedAndHandedOverIfUncommitted() {
        assertThat(this.claims.tryClaim("id", "first")).isTrue();
        assertThat(this.claims.tryClaim("id", "second")).isFalse();

        assertThat(this.claims.release("id")).isEqualTo("second");
        // The handed-over copy claims the ID afresh.
        assertThat(this.claims.tryClaim("id", "second")).isTrue();
        assertThat(this.claims.release("id")).isNull();
    }

    @Test
    void parkedCopyIsDiscardedOnceCommitted() {
        assertThat(this.claims.tryClaim("id", "first")).isTrue();
        assertThat(this.claims.tryClaim("id", "second")).isFalse();
        this.committed.add("id");

        assertThat(this.claims.release("id")).isNull();
        assertThat(this.claims.tryClaim("id", "third")).isFalse();
    }

    @Test
    void onlyTheFirstDuplicateIsParked() {
        assertThat(this.claims.tryClaim("id", "first")).isTrue();
        assertThat(this.claims.tryClaim("id", "second")).isFalse();
        assertThat(this.claims.tryClaim("id", "third")).isFalse();

        assertThat(this.claims.release("id")).isEqualTo("second");
    }

    @Test
    void releaseWithoutDuplicateReturnsNothingAndAllowsReclaim() {
        assertThat(this.claims.tryClaim("id", "first")).isTrue();
        assertThat(this.claims.release("id")).isNull();
        assertThat(this.claims.tryClaim("id", "retry")).isTrue();
    }

    @ParameterizedTest
    @NullAndEmptySource
    void blankIdsAreNeverClaimed(String id) {
        assertThat(this.claims.tryClaim(id, "first")).isTrue();
        assertThat(this.claims.tryClaim(id, "second")).isTrue();
        assertThat(this.claims.release(id)).isNull();
    }
}
