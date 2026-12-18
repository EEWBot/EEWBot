package net.teamfruit.eewbot.registry.destination.delivery;

import com.google.gson.JsonParser;
import net.teamfruit.eewbot.EEWFilterClassifier;
import net.teamfruit.eewbot.entity.SeismicIntensity;
import net.teamfruit.eewbot.registry.destination.model.ChannelFilter;
import net.teamfruit.eewbot.registry.destination.model.ChannelWebhook;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;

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
                WebhookSenderTargets targets = partition.webhookSenderTargets();
                assertThat(targets).isNotNull();

                Map<String, List<String>> expected = partition.webhook().values().stream()
                        .collect(Collectors.groupingBy(DeliveryTarget::lang,
                                Collectors.mapping(DeliveryTarget::webhookUrl, Collectors.toList())));
                for (String lang : LANGS) {
                    List<String> want = expected.getOrDefault(lang, List.of());
                    assertThat(targets.isEmpty(lang)).isEqualTo(want.isEmpty());
                    assertThat(decode(targets, lang)).containsExactlyInAnyOrderElementsOf(want);
                }
                assertThat(targets.isEmpty("ko_kp")).isTrue();
            }
        }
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
        WebhookSenderTargets targets = snapshot.getPartitionedByWebhook(EEWFilterClassifier.classifyTsunami()).webhookSenderTargets();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        targets.writeTo("ja_jp", out);
        assertThat(out.toString(StandardCharsets.UTF_8))
                .isEqualTo("\"https://discord.com/api/webhooks/1/a?thread_id\\u003d2\"");
    }

    private static List<String> decode(WebhookSenderTargets targets, String lang) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write('[');
        targets.writeTo(lang, out);
        out.write(']');
        List<String> urls = new ArrayList<>();
        JsonParser.parseString(out.toString(StandardCharsets.UTF_8)).getAsJsonArray().forEach(e -> urls.add(e.getAsString()));
        return urls;
    }
}
