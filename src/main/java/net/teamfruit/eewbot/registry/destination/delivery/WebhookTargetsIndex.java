package net.teamfruit.eewbot.registry.destination.delivery;

import net.teamfruit.eewbot.Codecs;
import net.teamfruit.eewbot.entity.SeismicIntensity;
import net.teamfruit.eewbot.registry.destination.model.ChannelFilter;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Pre-serialized webhook-sender targets for the filters the delivery path uses.
 * <p>
 * Delivery filters select one event kind (EEW alert, EEW prediction, quake info or tsunami),
 * optionally a decimation setting and optionally a maximum intensity. Channels are bucketed by
 * (kind, decimation, lang) and each bucket is sorted by minimum intensity, so the channels that pass
 * an intensity filter are always a prefix of the bucket. Each bucket keeps one UTF-8 buffer of its
 * JSON-encoded webhook URLs plus the end offset of every prefix, so a lookup is a binary search.
 */
final class WebhookTargetsIndex {

    private enum Kind {EEW_ALERT, EEW_PREDICTION, QUAKE_INFO, TSUNAMI}

    private static final int NO_INTENSITY = Integer.MAX_VALUE;

    /**
     * @param codes minimum intensity codes, ascending; channels without one sort last
     * @param ends  ends[k] is the byte length of the first k JSON strings joined with commas
     */
    private record Bucket(int[] codes, int[] ends, byte[] json) {

        int prefixEnd(SeismicIntensity intensity) {
            if (intensity == null) {
                return this.ends[this.codes.length];
            }
            // Number of channels whose minimum intensity is at most the filter's.
            int lo = 0, hi = this.codes.length;
            int code = intensity.getCode();
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (this.codes[mid] <= code) lo = mid + 1;
                else hi = mid;
            }
            return this.ends[lo];
        }
    }

    // [kind][decimation ? 1 : 0] -> lang -> bucket
    private final List<List<Map<String, Bucket>>> buckets;

    WebhookTargetsIndex(DeliverySnapshot.DeliveryChannel[] webhookChannels) {
        Map<String, byte[]> encodedUrls = new HashMap<>();
        List<List<Map<String, List<DeliverySnapshot.DeliveryChannel>>>> grouped = new ArrayList<>();
        for (Kind ignored : Kind.values()) {
            grouped.add(List.of(new HashMap<>(), new HashMap<>()));
        }
        for (DeliverySnapshot.DeliveryChannel channel : webhookChannels) {
            for (Kind kind : Kind.values()) {
                if (subscribes(channel, kind)) {
                    grouped.get(kind.ordinal()).get(channel.eewDecimation() ? 1 : 0)
                            .computeIfAbsent(channel.lang(), k -> new ArrayList<>()).add(channel);
                }
            }
        }

        List<List<Map<String, Bucket>>> built = new ArrayList<>();
        for (List<Map<String, List<DeliverySnapshot.DeliveryChannel>>> byDecimation : grouped) {
            List<Map<String, Bucket>> builtByDecimation = new ArrayList<>(2);
            for (Map<String, List<DeliverySnapshot.DeliveryChannel>> byLang : byDecimation) {
                Map<String, Bucket> builtByLang = new HashMap<>();
                byLang.forEach((lang, channels) -> builtByLang.put(lang, buildBucket(channels, encodedUrls)));
                builtByDecimation.add(Collections.unmodifiableMap(builtByLang));
            }
            built.add(List.copyOf(builtByDecimation));
        }
        this.buckets = List.copyOf(built);
    }

    private static boolean subscribes(DeliverySnapshot.DeliveryChannel channel, Kind kind) {
        return switch (kind) {
            case EEW_ALERT -> channel.eewAlert();
            case EEW_PREDICTION -> channel.eewPrediction();
            case QUAKE_INFO -> channel.quakeInfo();
            case TSUNAMI -> channel.tsunami();
        };
    }

    private static int intensityCode(DeliverySnapshot.DeliveryChannel channel) {
        return channel.minIntensity() != null ? channel.minIntensity().getCode() : NO_INTENSITY;
    }

    private static Bucket buildBucket(List<DeliverySnapshot.DeliveryChannel> channels, Map<String, byte[]> encodedUrls) {
        channels.sort(Comparator.comparingInt(WebhookTargetsIndex::intensityCode));
        int[] codes = new int[channels.size()];
        int[] ends = new int[channels.size() + 1];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < channels.size(); i++) {
            DeliverySnapshot.DeliveryChannel channel = channels.get(i);
            codes[i] = intensityCode(channel);
            if (i > 0) {
                out.write(',');
            }
            // Same encoder as the generic path, so both produce byte-identical strings.
            byte[] url = encodedUrls.computeIfAbsent(channel.webhook().getUrl(),
                    u -> Codecs.GSON.toJson(u).getBytes(StandardCharsets.UTF_8));
            out.write(url, 0, url.length);
            ends[i + 1] = out.size();
        }
        return new Bucket(codes, ends, out.toByteArray());
    }

    /**
     * Look up the pre-serialized targets for a filter.
     *
     * @return the targets, or {@code null} if the filter is not one this index covers
     */
    WebhookSenderTargets lookup(ChannelFilter filter) {
        if (filter == null) {
            return null;
        }
        Kind kind = kindOf(filter);
        if (kind == null) {
            return null;
        }
        if (filter.isHasGuildPresent() || filter.isGuildIdPresent() || filter.isChannelIdPresent()
                || filter.isThreadIdPresent() || filter.isIsThreadPresent() || filter.isWebhookIdPresent()) {
            return null;
        }
        SeismicIntensity intensity = null;
        if (filter.isIntensityPresent()) {
            intensity = filter.getIntensity();
            if (intensity == null) {
                return null;
            }
        }

        List<Map<String, Bucket>> byDecimation = this.buckets.get(kind.ordinal());
        Map<String, List<WebhookSenderTargets.Slice>> slices = new HashMap<>();
        for (int decimation = 0; decimation <= 1; decimation++) {
            if (filter.isEewDecimationPresent() && filter.getEewDecimation() != (decimation == 1)) {
                continue;
            }
            for (Map.Entry<String, Bucket> entry : byDecimation.get(decimation).entrySet()) {
                Bucket bucket = entry.getValue();
                int end = bucket.prefixEnd(intensity);
                if (end > 0) {
                    slices.computeIfAbsent(entry.getKey(), k -> new ArrayList<>(2))
                            .add(new WebhookSenderTargets.Slice(bucket.json(), end));
                }
            }
        }
        Map<String, WebhookSenderTargets.Slice[]> result = new HashMap<>(DeliverySnapshot.capacityFor(slices.size()));
        slices.forEach((lang, list) -> result.put(lang, list.toArray(new WebhookSenderTargets.Slice[0])));
        return new WebhookSenderTargets(result);
    }

    /**
     * The single event kind a filter selects, or {@code null} if it selects none or several,
     * or excludes one (e.g. {@code eewAlert(false)}).
     */
    private static Kind kindOf(ChannelFilter filter) {
        Kind kind = null;
        int present = 0;
        if (filter.isEewAlertPresent()) {
            present++;
            kind = filter.getEewAlert() ? Kind.EEW_ALERT : null;
        }
        if (filter.isEewPredictionPresent()) {
            present++;
            kind = filter.getEewPrediction() ? Kind.EEW_PREDICTION : null;
        }
        if (filter.isQuakeInfoPresent()) {
            present++;
            kind = filter.getQuakeInfo() ? Kind.QUAKE_INFO : null;
        }
        if (filter.isTsunamiPresent()) {
            present++;
            kind = filter.getTsunami() ? Kind.TSUNAMI : null;
        }
        return present == 1 ? kind : null;
    }
}
