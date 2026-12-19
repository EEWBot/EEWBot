package net.teamfruit.eewbot.registry.destination.delivery;

import net.teamfruit.eewbot.entity.SeismicIntensity;
import net.teamfruit.eewbot.registry.destination.model.ChannelFilter;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pre-serialized webhook-sender targets, memoized per filter set (a single filter, or the filters of a delivery
 * that matches any of them, such as an EEW cancellation).
 * <p>
 * The index knows nothing about event kinds: which channels a filter selects is decided by
 * {@link ChannelFilter#testIgnoringIntensity} alone, so a new kind of information needs no change here.
 * For each list of {@link ChannelFilter#selectionKey()}s, the selected channels are grouped by which filters they
 * match, then bucketed by language and sorted
 * by minimum intensity, so the channels that also pass the filter's intensity threshold are always a prefix
 * of each bucket, whose length per threshold is kept in a small table. Each bucket keeps one UTF-8 buffer of its
 * JSON-encoded webhook URLs plus the end offset of every entry, so a lookup is a table read and any run of entries
 * can be sent as a batch without copying.
 * <p>
 * Buckets are built on first use, or ahead of time with {@link #warmUp}. The snapshot is immutable, so they
 * never go stale; a reload builds a new index. Only the buckets stay resident: no separate cache of encoded URLs.
 */
final class WebhookTargetsIndex {

    /**
     * Bound on memoized selections; filters past it are served by the generic encoder instead.
     */
    static final int MAX_SELECTIONS = 64;

    /**
     * Bound on the filters of one set (a set of k filters has up to 2^k - 1 groups); larger sets use the generic encoder.
     */
    static final int MAX_FILTERS_PER_SET = 4;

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

    /**
     * The channels a set of filters selects, grouped by which of the filters they match.
     *
     * @param groups membership bit mask (bit i set: matches filter i, ignoring intensity) -> lang -> bucket;
     *               groups are disjoint, so their union has no duplicates
     */
    private record Selection(Map<Integer, Map<String, Bucket>> groups) {
    }

    private final DeliverySnapshot.DeliveryChannel[] webhookChannels;
    private final Map<List<ChannelFilter.SelectionKey>, Selection> selections = new ConcurrentHashMap<>();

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
     * Build the selections of the given filter sets now, so their first delivery does not pay for it.
     * <p>
     * A URL is in the selections of several sets, so each is JSON-encoded once for all of them. The encodings are
     * dropped afterwards rather than kept for the snapshot's lifetime: every selection's buffer already holds a copy,
     * and a selection built later on a delivery encodes its URLs again.
     */
    void warmUp(Collection<List<ChannelFilter>> filterSets) {
        Map<String, byte[]> encodedUrls = new HashMap<>();
        for (List<ChannelFilter> filters : filterSets) {
            if (isServed(filters)) {
                selectionFor(filters, encodedUrls);
            }
        }
    }

    int selectionCount() {
        return this.selections.size();
    }

    /**
     * Look up the pre-serialized targets of the channels matching any of the filters.
     * <p>
     * Within a group, a channel passes if it passes the intensity threshold of any filter it matches. Each threshold
     * is passed by a prefix of the group, so passing any of them is the longest of those prefixes.
     *
     * @return the targets, or {@code null} if a filter is {@code null} or has an intensity criterion without a value,
     * there are no or too many filters, or too many distinct filter sets to memoize
     */
    WebhookSenderTargets lookup(List<ChannelFilter> filters) {
        if (!isServed(filters)) {
            return null;
        }
        Selection selection = selectionFor(filters, null);
        if (selection == null) {
            return null;
        }
        Map<String, List<WebhookSenderTargets.Slice>> slices = new HashMap<>();
        selection.groups().forEach((mask, buckets) -> buckets.forEach((lang, bucket) -> {
            int count = 0;
            for (int i = 0; i < filters.size(); i++) {
                if ((mask & (1 << i)) != 0)
                    count = Math.max(count, bucket.prefixCount(filters.get(i)));
            }
            if (count > 0) {
                slices.computeIfAbsent(lang, k -> new ArrayList<>()).add(bucket.all().prefix(count));
            }
        }));
        Map<String, WebhookSenderTargets.Slice[]> result = new HashMap<>(DeliverySnapshot.capacityFor(slices.size()));
        slices.forEach((lang, list) -> result.put(lang, list.toArray(new WebhookSenderTargets.Slice[0])));
        return new WebhookSenderTargets(result);
    }

    private static boolean isServed(List<ChannelFilter> filters) {
        if (filters.isEmpty() || filters.size() > MAX_FILTERS_PER_SET) {
            return false;
        }
        for (ChannelFilter filter : filters) {
            if (filter == null || filter.isIntensityPresent() && filter.getIntensity() == null) {
                return false;
            }
        }
        return true;
    }

    /**
     * @param encodedUrls URL encodings to share with other selections built at the same time, or {@code null}
     */
    private Selection selectionFor(List<ChannelFilter> filters, Map<String, byte[]> encodedUrls) {
        List<ChannelFilter.SelectionKey> key = switch (filters.size()) {
            case 1 -> List.of(filters.get(0).selectionKey());
            case 2 -> List.of(filters.get(0).selectionKey(), filters.get(1).selectionKey());
            default -> filters.stream().map(ChannelFilter::selectionKey).toList();
        };
        Selection selection = this.selections.get(key);
        if (selection != null) {
            return selection;
        }
        if (this.selections.size() >= MAX_SELECTIONS) {
            return null;
        }
        return this.selections.computeIfAbsent(key, k -> build(filters, encodedUrls));
    }

    private Selection build(List<ChannelFilter> filters, Map<String, byte[]> encodedUrls) {
        // One pass in the snapshot's order: every group's and language's list comes out already sorted.
        Map<Integer, Map<String, List<DeliverySnapshot.DeliveryChannel>>> grouped = new HashMap<>();
        for (DeliverySnapshot.DeliveryChannel channel : this.webhookChannels) {
            int mask = 0;
            for (int i = 0; i < filters.size(); i++) {
                if (filters.get(i).testIgnoringIntensity(channel))
                    mask |= 1 << i;
            }
            if (mask != 0) {
                grouped.computeIfAbsent(mask, k -> new HashMap<>())
                        .computeIfAbsent(channel.lang(), k -> new ArrayList<>()).add(channel);
            }
        }
        Map<Integer, Map<String, Bucket>> groups = new HashMap<>(DeliverySnapshot.capacityFor(grouped.size()));
        grouped.forEach((mask, byLang) -> {
            Map<String, Bucket> buckets = new HashMap<>(DeliverySnapshot.capacityFor(byLang.size()));
            byLang.forEach((lang, channels) -> buckets.put(lang, buildBucket(channels, encodedUrls)));
            groups.put(mask, Collections.unmodifiableMap(buckets));
        });
        return new Selection(Collections.unmodifiableMap(groups));
    }

    /**
     * @param channels channels in {@link #BY_MIN_INTENSITY} order, as filtered from the snapshot's sorted array
     */
    private Bucket buildBucket(List<DeliverySnapshot.DeliveryChannel> channels, Map<String, byte[]> encodedUrls) {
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
        return new Bucket(passCounts, WebhookSenderTargets.Slice.encode(urls, ids, encodedUrls));
    }
}
