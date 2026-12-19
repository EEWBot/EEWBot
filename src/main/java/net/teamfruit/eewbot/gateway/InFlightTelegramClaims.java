package net.teamfruit.eewbot.gateway;

import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Predicate;

/**
 * Lets only one socket decode a telegram ID at a time without losing the redundancy of the
 * other socket.
 * <p>
 * A copy that arrives while the ID is in flight is parked (one per ID) instead of decoded.
 * When the claim ends, the parked copy is discarded if the ID was committed, and handed back
 * to the caller otherwise (decode/parse failure, test telegram, enqueue failure), so the
 * second socket's copy still gets its chance.
 *
 * @param <T> the undecoded message
 */
final class InFlightTelegramClaims<T> {

    private static final class Claim<T> {
        @Nullable T parked;
    }

    private final ConcurrentMap<String, Claim<T>> claims = new ConcurrentHashMap<>();
    private final Predicate<String> committed;

    /** @param committed whether a telegram ID has been committed by the sequencer */
    InFlightTelegramClaims(Predicate<String> committed) {
        this.committed = committed;
    }

    /**
     * Returns true when the caller now owns the ID and must decode the message, then call
     * {@link #release}. Returns false when the message must not be decoded now: the ID is
     * committed (dropped), or another socket owns it (parked, or dropped if a copy is already
     * parked). Blank IDs are never claimed and always return true; the sequencer still
     * deduplicates them by body hash.
     */
    boolean tryClaim(@Nullable String telegramId, T message) {
        if (StringUtils.isBlank(telegramId))
            return true;
        if (this.committed.test(telegramId))
            return false;
        boolean[] claimed = {false};
        this.claims.compute(telegramId, (id, claim) -> {
            if (claim == null) {
                claimed[0] = true;
                return new Claim<>();
            }
            if (claim.parked == null)
                claim.parked = message;
            return claim;
        });
        if (claimed[0] && this.committed.test(telegramId)) {
            // Another socket committed and released between the first check and the claim.
            // Anything parked in this window is a copy of the committed telegram.
            this.claims.remove(telegramId);
            return false;
        }
        return claimed[0];
    }

    /**
     * Ends a claim made by {@link #tryClaim}. Returns the parked copy when the ID is still
     * uncommitted; the caller must then process it as a new arrival. Returns null otherwise.
     */
    @Nullable T release(@Nullable String telegramId) {
        if (StringUtils.isBlank(telegramId))
            return null;
        // Removal is atomic with parking in tryClaim, so no copy can be parked into a released claim.
        Claim<T> claim = this.claims.remove(telegramId);
        if (claim == null || claim.parked == null || this.committed.test(telegramId))
            return null;
        return claim.parked;
    }
}
