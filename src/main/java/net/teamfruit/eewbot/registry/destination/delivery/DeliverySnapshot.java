package net.teamfruit.eewbot.registry.destination.delivery;

import net.teamfruit.eewbot.entity.SeismicIntensity;
import net.teamfruit.eewbot.registry.destination.model.ChannelFilter;
import net.teamfruit.eewbot.registry.destination.model.ChannelWebhook;

import java.util.*;

/**
 * Immutable snapshot of all delivery channels for zero-DB-access delivery path.
 * Thread-safe by immutability - can be safely swapped via AtomicReference.
 * Revision is a refresh hint and may lag behind the committed channel settings
 * (see DestinationConfigSource).
 */
public final class DeliverySnapshot {

    /**
     * Immutable record representing a delivery destination.
     */
    public record DeliveryChannel(
            long targetId,
            long channelId,
            Long threadId,
            Long guildId,
            boolean eewAlert,
            boolean eewPrediction,
            boolean eewDecimation,
            boolean quakeInfo,
            boolean tsunami,
            SeismicIntensity minIntensity,
            String lang,
            ChannelWebhook webhook
    ) {
        /**
         * Check if this is a guild channel.
         */
        public boolean isGuild() {
            return this.guildId != null;
        }

        /**
         * Convert to DeliveryTarget for delivery.
         */
        public DeliveryTarget toDeliveryTarget(long targetId) {
            return new DeliveryTarget(
                    targetId,
                    this.lang,
                    this.webhook != null ? this.webhook.getUrl() : null
            );
        }
    }

    private final long revision;
    private final Map<Long, DeliveryChannel> byTargetId;

    // Flat, pre-partitioned arrays: the delivery path only walks these, never the map.
    private final DeliveryChannel[] webhookChannels;
    private final DeliveryTarget[] webhookTargets;
    private final DeliveryChannel[] directChannels;
    private final DeliveryTarget[] directTargets;

    private final WebhookTargetsIndex webhookTargetsIndex;

    public DeliverySnapshot(long revision, List<DeliveryChannel> channels) {
        this.revision = revision;

        // A duplicated targetId keeps its first position and its last value, as the map always did.
        Map<Long, DeliveryChannel> targetMap = new LinkedHashMap<>(capacityFor(channels.size()));
        for (DeliveryChannel channel : channels) {
            targetMap.put(channel.targetId(), channel);
        }
        this.byTargetId = Collections.unmodifiableMap(targetMap);

        List<DeliveryChannel> withWebhook = new ArrayList<>();
        List<DeliveryChannel> withoutWebhook = new ArrayList<>();
        for (DeliveryChannel channel : targetMap.values()) {
            if (channel.webhook() != null) {
                withWebhook.add(channel);
            } else {
                withoutWebhook.add(channel);
            }
        }
        // Sorted once here for every filter's pre-serialized targets (see WebhookTargetsIndex); the targets
        // array is derived from the sorted one, so both stay index-aligned.
        withWebhook.sort(WebhookTargetsIndex.BY_MIN_INTENSITY);
        this.webhookChannels = withWebhook.toArray(new DeliveryChannel[0]);
        this.webhookTargets = toTargets(this.webhookChannels);
        this.directChannels = withoutWebhook.toArray(new DeliveryChannel[0]);
        this.directTargets = toTargets(this.directChannels);

        this.webhookTargetsIndex = new WebhookTargetsIndex(this.webhookChannels);
    }

    private static DeliveryTarget[] toTargets(DeliveryChannel[] channels) {
        DeliveryTarget[] targets = new DeliveryTarget[channels.length];
        for (int i = 0; i < channels.length; i++) {
            targets[i] = channels[i].toDeliveryTarget(channels[i].targetId());
        }
        return targets;
    }

    static int capacityFor(int size) {
        return (int) Math.min(Integer.MAX_VALUE, (long) Math.ceil(size / 0.75d) + 1);
    }

    /**
     * Pre-serialize the webhook-sender targets of the given filters now rather than on their first delivery.
     */
    public void warmUp(Collection<ChannelFilter> filters) {
        this.webhookTargetsIndex.warmUp(filters);
    }

    int preSerializedSelections() {
        return this.webhookTargetsIndex.selectionCount();
    }

    public long getRevision() {
        return this.revision;
    }

    public DeliveryChannel get(long targetId) {
        return this.byTargetId.get(targetId);
    }

    public int size() {
        return this.byTargetId.size();
    }

    /**
     * Get channels partitioned by webhook presence, applying the given filter.
     * The partition also carries the webhook-sender {@code targets} already serialized per language,
     * memoized per filter (see {@link WebhookTargetsIndex}).
     */
    public DeliveryPartition getPartitionedByWebhook(ChannelFilter filter) {
        Map<Long, DeliveryTarget> direct = select(this.directChannels, this.directTargets, filter);
        WebhookSenderTargets webhookSenderTargets = this.webhookTargetsIndex.lookup(filter);
        if (webhookSenderTargets == null) {
            return new DeliveryPartition(select(this.webhookChannels, this.webhookTargets, filter), direct);
        }
        // The webhook map is only needed if delivery falls back from webhook-sender; build it then.
        return new DeliveryPartition(() -> select(this.webhookChannels, this.webhookTargets, filter), direct,
                webhookSenderTargets, this::webhookTarget);
    }

    /**
     * The target of a webhook channel by ID, for IDs of this snapshot's pre-serialized batches: they were selected
     * by the partition's filter when the batches were built, so the filter is not evaluated again.
     */
    private DeliveryTarget webhookTarget(long targetId) {
        DeliveryChannel channel = this.byTargetId.get(targetId);
        return channel != null && channel.webhook() != null ? channel.toDeliveryTarget(targetId) : null;
    }

    private static Map<Long, DeliveryTarget> select(DeliveryChannel[] channels, DeliveryTarget[] targets, ChannelFilter filter) {
        if (channels.length == 0) {
            return Map.of();
        }
        Map<Long, DeliveryTarget> selected = new HashMap<>(capacityFor(channels.length));
        for (int i = 0; i < channels.length; i++) {
            if (filter == null || filter.test(channels[i])) {
                DeliveryTarget target = targets[i];
                selected.put(target.targetId(), target);
            }
        }
        return Collections.unmodifiableMap(selected);
    }
}
