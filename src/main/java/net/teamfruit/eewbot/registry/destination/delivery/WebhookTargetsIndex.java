package net.teamfruit.eewbot.registry.destination.delivery;

import net.teamfruit.eewbot.entity.SeismicIntensity;
import net.teamfruit.eewbot.registry.destination.model.ChannelFilter;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pre-serialized webhook-sender targets, memoized per filter.
 * <p>
 * The index knows nothing about event kinds: which channels a filter selects is decided by
 * {@link ChannelFilter#testIgnoringIntensity} alone, so a new kind of information needs no change here.
 * For each {@link ChannelFilter#selectionKey()} the selected channels are bucketed by language and sorted
 * by minimum intensity, so the channels that also pass the filter's intensity threshold are always a prefix
 * of each bucket, whose length per threshold is kept in a small table. Each bucket keeps one UTF-8 buffer of its
 * JSON-encoded webhook URLs plus the end offset of every entry, so a lookup is a table read and any run of entries
 * can be sent as a batch without copying.
 * <p>
 * Buckets are built on first use, or ahead of time with {@link #warmUp}. The snapshot is immutable, so they
 * never go stale; a reload builds a new index.
 */
final class WebhookTargetsIndex {

    /**
     * Bound on memoized selections; filters past it are served by the generic encoder instead.
     */
    static final int MAX_SELECTIONS = 64;

    /**
     * Minimum intensity ascending, channels without one last: the order in which passing the threshold is monotonic.
     * The snapshot sorts its webhook channels this way once; filtering keeps the order, so no selection sorts again.
     */
    static final Comparator<DeliverySnapshot.DeliveryChannel> BY_MIN_INTENSITY = Comparator.comparing(
            DeliverySnapshot.DeliveryChannel::minIntensity,
            Comparator.nullsLast(Comparator.comparingInt(SeismicIntensity::getCode)));

    /**
     * One filter per intensity threshold, used only for {@link ChannelFilter#testIntensity}: what passes a threshold
     * stays decided by ChannelFilter alone.
     */
    private static final ChannelFilter[] THRESHOLDS = Arrays.stream(SeismicIntensity.values())
            .map(intensity -> ChannelFilter.builder().intensity(intensity).build())
            .toArray(ChannelFilter[]::new);

    /**
     * @param passCounts passCounts[intensity.ordinal()] is the number of leading channels that pass that intensity
     *                   threshold; with no threshold every channel passes, those without a minimum intensity included
     * @param all        every channel of the bucket, in {@link #BY_MIN_INTENSITY} order
     */
    private record Bucket(int[] passCounts, WebhookSenderTargets.Slice all) {

        /**
         * Number of channels that pass the filter's intensity threshold: a table lookup.
         */
        int prefixCount(ChannelFilter filter) {
            return filter.isIntensityPresent() ? this.passCounts[filter.getIntensity().ordinal()] : this.all.count();
        }
    }

    private final DeliverySnapshot.DeliveryChannel[] webhookChannels;
    private final Map<List<Object>, Map<String, Bucket>> selections = new ConcurrentHashMap<>();
    private final Map<String, byte[]> encodedUrls = new ConcurrentHashMap<>();

    /**
     * @param webhookChannels webhook channels sorted by {@link #BY_MIN_INTENSITY}
     */
    WebhookTargetsIndex(DeliverySnapshot.DeliveryChannel[] webhookChannels) {
        // Prefix lookups rely on the order; a caller that stopped sorting must fail loudly, not select wrongly.
        for (int i = 1; i < webhookChannels.length; i++) {
            if (BY_MIN_INTENSITY.compare(webhookChannels[i - 1], webhookChannels[i]) > 0)
                throw new IllegalArgumentException("Webhook channels must be sorted by minimum intensity");
        }
        this.webhookChannels = webhookChannels;
    }

    /**
     * Build the buckets of the given filters now, so their first delivery does not pay for it.
     */
    void warmUp(Collection<ChannelFilter> filters) {
        for (ChannelFilter filter : filters) {
            bucketsFor(filter);
        }
    }

    int selectionCount() {
        return this.selections.size();
    }

    /**
     * Look up the pre-serialized targets for a filter.
     *
     * @return the targets, or {@code null} if the filter is {@code null}, has an intensity criterion without
     * a value, or there are too many distinct filters to memoize
     */
    WebhookSenderTargets lookup(ChannelFilter filter) {
        if (filter == null || filter.isIntensityPresent() && filter.getIntensity() == null) {
            return null;
        }
        Map<String, Bucket> buckets = bucketsFor(filter);
        if (buckets == null) {
            return null;
        }
        Map<String, WebhookSenderTargets.Slice[]> slices = new HashMap<>(DeliverySnapshot.capacityFor(buckets.size()));
        buckets.forEach((lang, bucket) -> {
            int count = bucket.prefixCount(filter);
            if (count > 0) {
                slices.put(lang, new WebhookSenderTargets.Slice[]{bucket.all().prefix(count)});
            }
        });
        return new WebhookSenderTargets(slices);
    }

    private Map<String, Bucket> bucketsFor(ChannelFilter filter) {
        List<Object> key = filter.selectionKey();
        Map<String, Bucket> buckets = this.selections.get(key);
        if (buckets != null) {
            return buckets;
        }
        if (this.selections.size() >= MAX_SELECTIONS) {
            return null;
        }
        return this.selections.computeIfAbsent(key, k -> build(filter));
    }

    private Map<String, Bucket> build(ChannelFilter filter) {
        // One pass in the snapshot's order: every language's list comes out already sorted.
        Map<String, List<DeliverySnapshot.DeliveryChannel>> byLang = new HashMap<>();
        for (DeliverySnapshot.DeliveryChannel channel : this.webhookChannels) {
            if (filter.testIgnoringIntensity(channel)) {
                byLang.computeIfAbsent(channel.lang(), k -> new ArrayList<>()).add(channel);
            }
        }
        Map<String, Bucket> buckets = new HashMap<>(DeliverySnapshot.capacityFor(byLang.size()));
        byLang.forEach((lang, channels) -> buckets.put(lang, buildBucket(channels)));
        return Collections.unmodifiableMap(buckets);
    }

    /**
     * @param channels channels in {@link #BY_MIN_INTENSITY} order, as filtered from the snapshot's sorted array
     */
    private Bucket buildBucket(List<DeliverySnapshot.DeliveryChannel> channels) {
        long[] ids = new long[channels.size()];
        List<String> urls = new ArrayList<>(channels.size());
        for (int i = 0; i < channels.size(); i++) {
            DeliverySnapshot.DeliveryChannel channel = channels.get(i);
            ids[i] = channel.targetId();
            urls.add(channel.webhook().getUrl());
        }
        // testIntensity is monotonic in this order, so each threshold's passing channels are a prefix.
        int[] passCounts = new int[THRESHOLDS.length];
        for (int t = 0; t < THRESHOLDS.length; t++) {
            int lo = 0, hi = channels.size();
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (THRESHOLDS[t].testIntensity(channels.get(mid).minIntensity())) lo = mid + 1;
                else hi = mid;
            }
            passCounts[t] = lo;
        }
        return new Bucket(passCounts, WebhookSenderTargets.Slice.encode(urls, ids, this.encodedUrls));
    }
}
