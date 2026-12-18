package net.teamfruit.eewbot.registry.destination.delivery;

import com.google.gson.JsonParser;
import net.teamfruit.eewbot.EEWFilterClassifier;
import net.teamfruit.eewbot.entity.SeismicIntensity;
import net.teamfruit.eewbot.registry.destination.model.ChannelFilter;
import net.teamfruit.eewbot.registry.destination.model.ChannelWebhook;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookTargetsIndexTest {

    private static final List<String> LANGS = Arrays.asList("ja_jp", "en_us", "zh_tw");

    private static DeliverySnapshot randomSnapshot(long seed, int size) {
        Random random = new Random(seed);
        SeismicIntensity[] intensities = SeismicIntensity.values();
        List<DeliverySnapshot.DeliveryChannel> channels = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            ChannelWebhook webhook = random.nextInt(4) == 0 ? null
                    : ChannelWebhook.of(1000L + i, "tok-" + i, random.nextBoolean() ? 5000L + i : null);
            channels.add(new DeliverySnapshot.DeliveryChannel(i, i, null, random.nextBoolean() ? 1L : null,
                    random.nextBoolean(), random.nextBoolean(), random.nextBoolean(), random.nextBoolean(), random.nextBoolean(),
                    random.nextInt(12) == 0 ? null : intensities[random.nextInt(intensities.length)],
                    LANGS.get(random.nextInt(LANGS.size())), webhook));
        }
        // Duplicate targetIds: the last value wins, as in the map.
        channels.add(new DeliverySnapshot.DeliveryChannel(1, 1, null, null, true, true, false, true, true,
                SeismicIntensity.ONE, "ja_jp", ChannelWebhook.of(77L, "dup")));
        return new DeliverySnapshot(seed, channels);
    }

    private static List<ChannelFilter> supportedFilters() {
        List<ChannelFilter> filters = new ArrayList<>();
        for (SeismicIntensity intensity : SeismicIntensity.values()) {
            for (boolean warning : new boolean[]{true, false}) {
                for (boolean important : new boolean[]{true, false}) {
                    filters.add(EEWFilterClassifier.classifyEEW(warning, important, intensity));
                }
            }
            filters.add(EEWFilterClassifier.classifyQuakeInfo(intensity));
            filters.add(ChannelFilter.builder().eewAlert(true).eewDecimation(true).intensity(intensity).build());
        }
        filters.add(EEWFilterClassifier.classifyQuakeInfo(null));
        filters.add(EEWFilterClassifier.classifyTsunami());
        filters.add(ChannelFilter.builder().eewAlert(true).build());
        filters.add(ChannelFilter.builder().eewPrediction(true).build());
        return filters;
    }

    @Test
    void preSerializedTargetsMatchTheFilteredWebhookChannels() {
        for (long seed = 0; seed < 20; seed++) {
            DeliverySnapshot snapshot = randomSnapshot(seed, 300);
            for (ChannelFilter filter : supportedFilters()) {
                DeliveryPartition partition = snapshot.getPartitionedByWebhook(filter);
                assertThat(partition.webhookSenderTargets()).isNotNull();
                for (int maxTargets : new int[]{1, 7, 250}) {
                    assertBatchesCover(partition.webhookSenderTargets().batches(maxTargets), partition.webhook(), maxTargets);
                }
            }
        }
    }

    @Test
    void genericTargetsBatchTheGivenChannels() {
        DeliverySnapshot snapshot = randomSnapshot(3, 300);
        Map<Long, DeliveryTarget> webhook = snapshot.getPartitionedByWebhook(null).webhook();
        for (int maxTargets : new int[]{1, 7, 250, 10_000}) {
            assertBatchesCover(WebhookSenderTargets.of(webhook).batches(maxTargets), webhook, maxTargets);
        }
        assertThat(WebhookSenderTargets.of(Map.of()).batches(10)).isEmpty();
    }

    /**
     * Every webhook channel is in exactly one batch of its language, its URL at the position of its ID.
     */
    private static void assertBatchesCover(List<WebhookSenderBatch> batches, Map<Long, DeliveryTarget> webhook, int maxTargets) {
        List<Long> seen = new ArrayList<>();
        for (WebhookSenderBatch batch : batches) {
            List<String> urls = decode(batch);
            assertThat(urls).hasSize(batch.targetIds().length).isNotEmpty().hasSizeLessThanOrEqualTo(maxTargets);
            for (int i = 0; i < urls.size(); i++) {
                DeliveryTarget target = webhook.get(batch.targetIds()[i]);
                assertThat(target).isNotNull();
                assertThat(target.lang()).isEqualTo(batch.lang());
                assertThat(urls.get(i)).isEqualTo(target.webhookUrl());
                seen.add(target.targetId());
            }
        }
        assertThat(seen).containsExactlyInAnyOrderElementsOf(webhook.keySet());
    }

    @Test
    void otherFiltersAreNotPreSerialized() {
        DeliverySnapshot snapshot = randomSnapshot(1, 50);
        List<ChannelFilter> filters = Arrays.asList(
                null,
                ChannelFilter.builder().build(),
                ChannelFilter.builder().eewAlert(false).build(),
                ChannelFilter.builder().eewAlert(true).eewPrediction(true).build(),
                ChannelFilter.builder().eewDecimation(false).build(),
                ChannelFilter.builder().intensity(SeismicIntensity.THREE).build(),
                ChannelFilter.builder().quakeInfo(true).hasGuild(true).build(),
                ChannelFilter.builder().tsunami(true).webhookId(77L).build(),
                ChannelFilter.builder().eewAlert(true).isThread(false).build());
        for (ChannelFilter filter : filters) {
            assertThat(snapshot.getPartitionedByWebhook(filter).webhookSenderTargets()).isNull();
        }
    }

    @Test
    void targetsAreEncodedLikeGson() {
        DeliverySnapshot snapshot = new DeliverySnapshot(1L, List.of(new DeliverySnapshot.DeliveryChannel(
                1L, 1L, 2L, null, false, false, false, false, true, SeismicIntensity.ONE, "ja_jp",
                ChannelWebhook.of(1L, "a", 2L))));
        List<WebhookSenderBatch> batches = snapshot.getPartitionedByWebhook(EEWFilterClassifier.classifyTsunami())
                .webhookSenderTargets().batches(250);
        assertThat(batches).hasSize(1);
        WebhookSenderBatch batch = batches.getFirst();
        assertThat(new String(batch.json(), batch.offset(), batch.length(), StandardCharsets.UTF_8))
                .isEqualTo("\"https://discord.com/api/webhooks/1/a?thread_id\\u003d2\"");
    }

    private static List<String> decode(WebhookSenderBatch batch) {
        String json = "[" + new String(batch.json(), batch.offset(), batch.length(), StandardCharsets.UTF_8) + "]";
        List<String> urls = new ArrayList<>();
        JsonParser.parseString(json).getAsJsonArray().forEach(e -> urls.add(e.getAsString()));
        return urls;
    }
}
