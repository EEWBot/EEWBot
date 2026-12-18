package net.teamfruit.eewbot.registry.destination.model;

import net.teamfruit.eewbot.entity.SeismicIntensity;
import net.teamfruit.eewbot.registry.destination.delivery.DeliverySnapshot;

import java.util.Arrays;
import java.util.Objects;

/**
 * Immutable set of delivery criteria. Delivery keeps filters around (lazily built fallback targets, warm-up
 * registration), so a filter must never change once built: {@link Builder#build()} returns a new instance each time.
 */
public final class ChannelFilter {

    private final Boolean hasGuild;
    private final boolean hasGuildPresent;
    private final long guildId;
    private final boolean guildIdPresent;
    private final long channelId;
    private final boolean channelIdPresent;
    private final Long threadId;
    private final boolean threadIdPresent;
    private final Boolean isThread;
    private final boolean isThreadPresent;
    private final boolean eewAlert;
    private final boolean eewAlertPresent;
    private final boolean eewPrediction;
    private final boolean eewPredictionPresent;
    private final boolean eewDecimation;
    private final boolean eewDecimationPresent;
    private final boolean quakeInfo;
    private final boolean quakeInfoPresent;
    private final boolean tsunami;
    private final boolean tsunamiPresent;
    private final SeismicIntensity intensity;
    private final boolean intensityPresent;
    private final long webhookId;
    private final boolean webhookIdPresent;
    /**
     * Derived from the fields above when the filter is built; the filter is immutable, so it never goes stale.
     */
    private final SelectionKey selectionKey;

    private ChannelFilter(Builder builder) {
        this.hasGuild = builder.hasGuild;
        this.hasGuildPresent = builder.hasGuildPresent;
        this.guildId = builder.guildId;
        this.guildIdPresent = builder.guildIdPresent;
        this.channelId = builder.channelId;
        this.channelIdPresent = builder.channelIdPresent;
        this.threadId = builder.threadId;
        this.threadIdPresent = builder.threadIdPresent;
        this.isThread = builder.isThread;
        this.isThreadPresent = builder.isThreadPresent;
        this.eewAlert = builder.eewAlert;
        this.eewAlertPresent = builder.eewAlertPresent;
        this.eewPrediction = builder.eewPrediction;
        this.eewPredictionPresent = builder.eewPredictionPresent;
        this.eewDecimation = builder.eewDecimation;
        this.eewDecimationPresent = builder.eewDecimationPresent;
        this.quakeInfo = builder.quakeInfo;
        this.quakeInfoPresent = builder.quakeInfoPresent;
        this.tsunami = builder.tsunami;
        this.tsunamiPresent = builder.tsunamiPresent;
        this.intensity = builder.intensity;
        this.intensityPresent = builder.intensityPresent;
        this.webhookId = builder.webhookId;
        this.webhookIdPresent = builder.webhookIdPresent;
        this.selectionKey = new SelectionKey(new Object[]{
                this.hasGuildPresent, this.hasGuild,
                this.guildIdPresent, this.guildId,
                this.channelIdPresent, this.channelId,
                this.threadIdPresent, this.threadId,
                this.isThreadPresent, this.isThread,
                this.eewAlertPresent, this.eewAlert,
                this.eewPredictionPresent, this.eewPrediction,
                this.eewDecimationPresent, this.eewDecimation,
                this.quakeInfoPresent, this.quakeInfo,
                this.tsunamiPresent, this.tsunami,
                this.webhookIdPresent, this.webhookId});
    }

    public boolean isHasGuildPresent() {
        return this.hasGuildPresent;
    }

    public boolean isGuildIdPresent() {
        return this.guildIdPresent;
    }

    public boolean isChannelIdPresent() {
        return this.channelIdPresent;
    }

    public boolean isThreadIdPresent() {
        return this.threadIdPresent;
    }

    public boolean isIsThreadPresent() {
        return this.isThreadPresent;
    }

    public boolean isEewAlertPresent() {
        return this.eewAlertPresent;
    }

    public boolean isEewPredictionPresent() {
        return this.eewPredictionPresent;
    }

    public boolean isEewDecimationPresent() {
        return this.eewDecimationPresent;
    }

    public boolean isQuakeInfoPresent() {
        return this.quakeInfoPresent;
    }

    public boolean isTsunamiPresent() {
        return this.tsunamiPresent;
    }

    public boolean isIntensityPresent() {
        return this.intensityPresent;
    }

    public boolean isWebhookIdPresent() {
        return this.webhookIdPresent;
    }

    public Boolean getHasGuild() {
        return this.hasGuild;
    }

    public long getGuildId() {
        return this.guildId;
    }

    public long getChannelId() {
        return this.channelId;
    }

    public Long getThreadId() {
        return this.threadId;
    }

    public Boolean getIsThread() {
        return this.isThread;
    }

    public boolean getEewAlert() {
        return this.eewAlert;
    }

    public boolean getEewPrediction() {
        return this.eewPrediction;
    }

    public boolean getEewDecimation() {
        return this.eewDecimation;
    }

    public boolean getQuakeInfo() {
        return this.quakeInfo;
    }

    public boolean getTsunami() {
        return this.tsunami;
    }

    public SeismicIntensity getIntensity() {
        return this.intensity;
    }

    public long getWebhookId() {
        return this.webhookId;
    }

    public boolean test(Channel channel) {
        if (this.hasGuildPresent && this.hasGuild != null && channel.isGuild() != this.hasGuild)
            return false;
        if (this.guildIdPresent && !Objects.equals(channel.getGuildId(), this.guildId))
            return false;
        if (this.channelIdPresent && !Objects.equals(channel.getChannelId(), this.channelId))
            return false;
        if (this.threadIdPresent && !Objects.equals(channel.getThreadId(), this.threadId))
            return false;
        if (this.isThreadPresent) {
            boolean channelIsThread = channel.getThreadId() != null;
            if (this.isThread != null && this.isThread != channelIsThread)
                return false;
        }
        if (this.eewAlertPresent && channel.isEewAlert() != this.eewAlert)
            return false;
        if (this.eewPredictionPresent && channel.isEewPrediction() != this.eewPrediction)
            return false;
        if (this.eewDecimationPresent && channel.isEewDecimation() != this.eewDecimation)
            return false;
        if (this.quakeInfoPresent && channel.isQuakeInfo() != this.quakeInfo)
            return false;
        if (this.tsunamiPresent && channel.isTsunami() != this.tsunami)
            return false;
        if (this.intensityPresent && channel.getMinIntensity().getCode() > this.intensity.getCode())
            return false;
        if (this.webhookIdPresent && channel.getWebhook() == null)
            return false;
        return !this.webhookIdPresent || channel.getWebhook().id() == this.webhookId;
    }

    public boolean test(DeliverySnapshot.DeliveryChannel channel) {
        return testIgnoringIntensity(channel) && testIntensity(channel.minIntensity());
    }

    /**
     * Whether the channel passes every criterion but the intensity threshold.
     * {@link #test(DeliverySnapshot.DeliveryChannel)} is exactly this and {@link #testIntensity(SeismicIntensity)};
     * the delivery snapshot relies on that to index channels by {@link #selectionKey()} and minimum intensity.
     */
    public boolean testIgnoringIntensity(DeliverySnapshot.DeliveryChannel channel) {
        if (this.hasGuildPresent && this.hasGuild != null && channel.isGuild() != this.hasGuild)
            return false;
        if (this.guildIdPresent && (channel.guildId() == null || channel.guildId() != this.guildId))
            return false;
        if (this.channelIdPresent && channel.channelId() != this.channelId)
            return false;
        if (this.threadIdPresent) {
            if (this.threadId == null) {
                if (channel.threadId() != null) return false;
            } else if (!this.threadId.equals(channel.threadId())) {
                return false;
            }
        }
        if (this.isThreadPresent) {
            boolean channelIsThread = channel.threadId() != null;
            if (this.isThread != null && this.isThread != channelIsThread)
                return false;
        }
        if (this.eewAlertPresent && channel.eewAlert() != this.eewAlert)
            return false;
        if (this.eewPredictionPresent && channel.eewPrediction() != this.eewPrediction)
            return false;
        if (this.eewDecimationPresent && channel.eewDecimation() != this.eewDecimation)
            return false;
        if (this.quakeInfoPresent && channel.quakeInfo() != this.quakeInfo)
            return false;
        if (this.tsunamiPresent && channel.tsunami() != this.tsunami)
            return false;
        if (this.webhookIdPresent) {
            if (channel.webhook() == null || channel.webhook().id() != this.webhookId)
                return false;
        }
        return true;
    }

    /**
     * Whether a channel with the given minimum intensity passes the intensity threshold.
     */
    public boolean testIntensity(SeismicIntensity minIntensity) {
        return !this.intensityPresent || minIntensity != null && minIntensity.getCode() <= this.intensity.getCode();
    }

    /**
     * Every criterion but the intensity threshold, as a value with equals/hashCode: two filters with equal keys
     * pass exactly the same channels in {@link #testIgnoringIntensity(DeliverySnapshot.DeliveryChannel)}.
     * A new criterion must be added to it in the constructor too (ChannelFilterTest checks that every field is).
     * <p>
     * Computed once when the filter is built, with its hash code, so looking up a delivery's memoized selection
     * allocates nothing and hashes a few ints.
     */
    public SelectionKey selectionKey() {
        return this.selectionKey;
    }

    /**
     * The value of {@link #selectionKey()}: the criteria in a fixed order, compared element by element, with the
     * hash code computed once.
     */
    public static final class SelectionKey {
        private final Object[] values;
        private final int hash;

        private SelectionKey(Object[] values) {
            this.values = values;
            this.hash = Arrays.hashCode(values);
        }

        @Override
        public boolean equals(Object o) {
            return this == o || o instanceof SelectionKey other && this.hash == other.hash && Arrays.equals(this.values, other.values);
        }

        @Override
        public int hashCode() {
            return this.hash;
        }

        @Override
        public String toString() {
            return Arrays.toString(this.values);
        }
    }

    public static ChannelFilter.Builder builder() {
        return new ChannelFilter.Builder();
    }

    public static class Builder {

        private Boolean hasGuild;
        private boolean hasGuildPresent;
        private long guildId;
        private boolean guildIdPresent;
        private long channelId;
        private boolean channelIdPresent;
        private Long threadId;
        private boolean threadIdPresent;
        private Boolean isThread;
        private boolean isThreadPresent;
        private boolean eewAlert;
        private boolean eewAlertPresent;
        private boolean eewPrediction;
        private boolean eewPredictionPresent;
        private boolean eewDecimation;
        private boolean eewDecimationPresent;
        private boolean quakeInfo;
        private boolean quakeInfoPresent;
        private boolean tsunami;
        private boolean tsunamiPresent;
        private SeismicIntensity intensity;
        private boolean intensityPresent;
        private long webhookId;
        private boolean webhookIdPresent;

        public Builder hasGuild(boolean hasGuild) {
            this.hasGuild = hasGuild;
            this.hasGuildPresent = true;
            return this;
        }

        public Builder guildId(long guildId) {
            this.guildId = guildId;
            this.guildIdPresent = true;
            return this;
        }

        public Builder channelId(long channelId) {
            this.channelId = channelId;
            this.channelIdPresent = true;
            return this;
        }

        public Builder threadId(Long threadId) {
            this.threadId = threadId;
            this.threadIdPresent = true;
            return this;
        }

        public Builder isThread(boolean isThread) {
            this.isThread = isThread;
            this.isThreadPresent = true;
            return this;
        }

        public Builder eewAlert(boolean eewAlert) {
            this.eewAlert = eewAlert;
            this.eewAlertPresent = true;
            return this;
        }

        public Builder eewPrediction(boolean eewPrediction) {
            this.eewPrediction = eewPrediction;
            this.eewPredictionPresent = true;
            return this;
        }

        public Builder eewDecimation(boolean eewDecimation) {
            this.eewDecimation = eewDecimation;
            this.eewDecimationPresent = true;
            return this;
        }

        public Builder quakeInfo(boolean quakeInfo) {
            this.quakeInfo = quakeInfo;
            this.quakeInfoPresent = true;
            return this;
        }

        public Builder tsunami(boolean tsunami) {
            this.tsunami = tsunami;
            this.tsunamiPresent = true;
            return this;
        }

        public Builder intensity(SeismicIntensity minIntensity) {
            this.intensity = minIntensity;
            this.intensityPresent = true;
            return this;
        }

        public Builder webhookId(long webhookId) {
            this.webhookId = webhookId;
            this.webhookIdPresent = true;
            return this;
        }

        /**
         * A new filter with the criteria set so far; later changes to this builder do not affect it.
         */
        public ChannelFilter build() {
            return new ChannelFilter(this);
        }
    }

}
