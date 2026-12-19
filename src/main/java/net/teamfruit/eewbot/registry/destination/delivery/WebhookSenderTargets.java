package net.teamfruit.eewbot.registry.destination.delivery;

import net.teamfruit.eewbot.Codecs;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * webhook-sender の {@code targets} を言語ごとに UTF-8 の JSON 文字列として事前シリアライズしたもの。
 * <p>
 * {@link DeliverySnapshot} 由来のものはスナップショット構築時のバッファを参照するだけなので、
 * 配信時には URL のエスケープも文字列の再構築も発生しない。
 */
public final class WebhookSenderTargets {

    /**
     * The first {@code count} entries of an encoded buffer.
     *
     * @param json  JSON strings joined with commas
     * @param ends  ends[k] is the byte length of the first k entries (with their separators)
     * @param ids   target ID of every entry
     * @param count number of entries this slice covers
     */
    record Slice(byte[] json, int[] ends, long[] ids, int count) {

        /**
         * @param encodedUrls encodings shared with other slices being built, or {@code null} to encode each URL here
         */
        static Slice encode(List<String> urls, long[] ids, Map<String, byte[]> encodedUrls) {
            int[] ends = new int[urls.size() + 1];
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (int i = 0; i < urls.size(); i++) {
                if (i > 0) {
                    out.write(',');
                }
                // Same encoder as the request body, so URLs are escaped exactly as Gson would.
                byte[] url = encodedUrls != null ? encodedUrls.computeIfAbsent(urls.get(i), Slice::encodeUrl) : encodeUrl(urls.get(i));
                out.write(url, 0, url.length);
                ends[i + 1] = out.size();
            }
            return new Slice(out.toByteArray(), ends, ids, urls.size());
        }

        private static byte[] encodeUrl(String url) {
            return Codecs.GSON.toJson(url).getBytes(StandardCharsets.UTF_8);
        }

        Slice prefix(int count) {
            return new Slice(this.json, this.ends, this.ids, count);
        }
    }

    private final Map<String, Slice[]> slicesByLang;
    private final int totalCount;

    /**
     * @param slicesByLang non-empty slices only
     */
    WebhookSenderTargets(Map<String, Slice[]> slicesByLang) {
        this.slicesByLang = slicesByLang;
        int total = 0;
        for (Slice[] slices : slicesByLang.values())
            for (Slice slice : slices)
                total += slice.count();
        this.totalCount = total;
    }

    /**
     * Number of targets, across languages.
     */
    public int totalCount() {
        return this.totalCount;
    }

    /**
     * Languages that have at least one target.
     */
    public Set<String> languages() {
        return Collections.unmodifiableSet(this.slicesByLang.keySet());
    }

    /**
     * Encode the given webhook targets, for partitions the snapshot did not pre-serialize.
     */
    public static WebhookSenderTargets of(Map<Long, DeliveryTarget> webhookTargets) {
        Map<String, List<DeliveryTarget>> byLang = new LinkedHashMap<>();
        for (DeliveryTarget target : webhookTargets.values()) {
            byLang.computeIfAbsent(target.lang(), k -> new ArrayList<>()).add(target);
        }
        Map<String, Slice[]> slices = new LinkedHashMap<>();
        byLang.forEach((lang, targets) -> {
            List<String> urls = new ArrayList<>(targets.size());
            long[] ids = new long[targets.size()];
            for (int i = 0; i < targets.size(); i++) {
                urls.add(targets.get(i).webhookUrl());
                ids[i] = targets.get(i).targetId();
            }
            slices.put(lang, new Slice[]{Slice.encode(urls, ids, null)});
        });
        return new WebhookSenderTargets(slices);
    }

    /**
     * Split the targets into per-language batches of at most {@code maxTargets} targets each.
     * Batches reference the encoded buffers and the target ID arrays; nothing is copied.
     */
    public List<WebhookSenderBatch> batches(int maxTargets) {
        if (maxTargets <= 0) {
            throw new IllegalArgumentException("maxTargets must be positive: " + maxTargets);
        }
        List<WebhookSenderBatch> batches = new ArrayList<>();
        this.slicesByLang.forEach((lang, slices) -> {
            for (Slice slice : slices) {
                for (int from = 0; from < slice.count(); from += maxTargets) {
                    int to = Math.min(slice.count(), from + maxTargets);
                    // Entry k starts right after the comma that follows entry k-1.
                    int offset = from == 0 ? 0 : slice.ends()[from] + 1;
                    batches.add(new WebhookSenderBatch(lang, slice.json(), offset, slice.ends()[to] - offset,
                            slice.ids(), from, to));
                }
            }
        });
        return batches;
    }
}
