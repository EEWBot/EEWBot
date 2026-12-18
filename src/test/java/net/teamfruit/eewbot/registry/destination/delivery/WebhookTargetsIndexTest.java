package net.teamfruit.eewbot.registry.destination.delivery;

import com.google.gson.JsonParser;
import net.teamfruit.eewbot.EEWFilterClassifier;
import net.teamfruit.eewbot.entity.SeismicIntensity;
import net.teamfruit.eewbot.registry.destination.model.ChannelFilter;
import net.teamfruit.eewbot.registry.destination.model.ChannelWebhook;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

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

    /**
     * Delivery filters, and arbitrary others: the index treats them all alike.
     */
    private static List<ChannelFilter> filters() {
        List<ChannelFilter> filters = new ArrayList<>();
        for (SeismicIntensity intensity : SeismicIntensity.values()) {
            for (boolean warning : new boolean[]{true, false}) {
                for (boolean important : new boolean[]{true, false}) {
                    filters.add(EEWFilterClassifier.classifyEEW(warning, important, intensity));
                }
            }
            filters.add(EEWFilterClassifier.classifyQuakeInfo(intensity));
            filters.add(ChannelFilter.builder().eewAlert(true).eewDecimation(true).intensity(intensity).build());
            filters.add(ChannelFilter.builder().intensity(intensity).build());
        }
        filters.add(EEWFilterClassifier.classifyQuakeInfo(null));
        filters.add(EEWFilterClassifier.classifyTsunami());
        filters.add(ChannelFilter.builder().build());
        filters.add(ChannelFilter.builder().eewAlert(true).build());
        filters.add(ChannelFilter.builder().eewAlert(false).build());
        filters.add(ChannelFilter.builder().eewAlert(true).eewPrediction(true).build());
        filters.add(ChannelFilter.builder().eewDecimation(false).build());
        filters.add(ChannelFilter.builder().quakeInfo(true).hasGuild(true).build());
        filters.add(ChannelFilter.builder().tsunami(true).webhookId(77L).build());
        filters.add(ChannelFilter.builder().eewAlert(true).isThread(false).build());
        filters.add(ChannelFilter.builder().channelId(5L).build());
        return filters;
    }

    @Test
    void preSerializedTargetsMatchTheFilteredWebhookChannels() {
        for (long seed = 0; seed < 20; seed++) {
            DeliverySnapshot snapshot = randomSnapshot(seed, 300);
            for (ChannelFilter filter : filters()) {
                DeliveryPartition partition = snapshot.getPartitionedByWebhook(filter);
                assertThat(partition.webhookSenderTargets()).isNotNull();
                // Count and languages come from the pre-serialized targets; they must agree with the map.
                int count = partition.webhookCount();
                Set<String> languages = partition.webhookLanguages();
                assertThat(count).isEqualTo(partition.webhook().size());
                assertThat(languages).isEqualTo(partition.webhook().values().stream().map(DeliveryTarget::lang).collect(Collectors.toSet()));
                for (int maxTargets : new int[]{1, 7, 250}) {
                    assertBatchesCover(partition.webhookSenderTargets().batches(maxTargets), partition.webhook(), maxTargets);
                }
            }
        }
    }

    /**
     * A filter set (such as an EEW cancellation's) selects the union of what its filters select, each channel once,
     * whichever filters a channel matches and whatever their intensity thresholds.
     */
    @Test
    void preSerializedTargetsOfAFilterSetMatchTheUnionOfItsFilters() {
        List<List<ChannelFilter>> sets = new ArrayList<>();
        List<SeismicIntensity> intensitiesOrNull = new ArrayList<>(Arrays.asList(SeismicIntensity.values()));
        intensitiesOrNull.add(null);
        for (SeismicIntensity warning : intensitiesOrNull) {
            for (SeismicIntensity forecast : intensitiesOrNull) {
                sets.add(EEWFilterClassifier.classifyDmdataCancellation(
                        new net.teamfruit.eewbot.entity.dmdata.DmdataEEWUpdate.DeliveryHistory(warning, forecast)));
            }
        }
        List<ChannelFilter> filters = filters();
        Random random = new Random(42);
        for (int i = 0; i < 40; i++) {
            List<ChannelFilter> set = new ArrayList<>();
            for (int k = 2 + random.nextInt(WebhookTargetsIndex.MAX_FILTERS_PER_SET - 1); k > 0; k--)
                set.add(filters.get(random.nextInt(filters.size())));
            sets.add(set);
        }

        for (long seed = 0; seed < 10; seed++) {
            DeliverySnapshot snapshot = randomSnapshot(seed, 300);
            for (List<ChannelFilter> set : sets) {
                Map<Long, DeliveryTarget> webhook = new HashMap<>();
                Map<Long, DeliveryTarget> direct = new HashMap<>();
                for (ChannelFilter filter : set) {
                    DeliveryPartition single = randomSnapshot(seed, 300).getPartitionedByWebhook(filter);
                    webhook.putAll(single.webhook());
                    direct.putAll(single.direct());
                }
                DeliveryPartition partition = snapshot.getPartitionedByWebhookMatchingAny(set);
                assertThat(partition.webhookSenderTargets()).as("set %s", set).isNotNull();
                assertThat(partition.webhookCount()).isEqualTo(webhook.size());
                assertThat(partition.webhookLanguages()).isEqualTo(webhook.values().stream().map(DeliveryTarget::lang).collect(Collectors.toSet()));
                for (int maxTargets : new int[]{1, 7, 250}) {
                    assertBatchesCover(partition.webhookSenderTargets().batches(maxTargets), webhook, maxTargets);
                }
                assertThat(partition.webhook()).isEqualTo(webhook);
                assertThat(partition.direct()).isEqualTo(direct);
                for (long id : webhook.keySet())
                    assertThat(partition.webhookTarget(id)).isEqualTo(webhook.get(id));
            }
        }
    }

    @Test
    void filterSetsDifferingOnlyInIntensityShareOneSelection() {
        DeliverySnapshot snapshot = randomSnapshot(1, 50);
        for (SeismicIntensity warning : SeismicIntensity.values()) {
            for (SeismicIntensity forecast : SeismicIntensity.values()) {
                snapshot.getPartitionedByWebhookMatchingAny(EEWFilterClassifier.classifyDmdataCancellation(
                        new net.teamfruit.eewbot.entity.dmdata.DmdataEEWUpdate.DeliveryHistory(warning, forecast)));
            }
        }
        assertThat(snapshot.preSerializedSelections()).isEqualTo(1);
        // A set is keyed by its filters in order: the single filters are selections of their own.
        snapshot.getPartitionedByWebhook(EEWFilterClassifier.classifyEEW(true, false, SeismicIntensity.ONE));
        assertThat(snapshot.preSerializedSelections()).isEqualTo(2);
    }

    @Test
    void filterSetsTooLargeFallBackToTheGenericEncoder() {
        DeliverySnapshot snapshot = randomSnapshot(1, 50);
        List<ChannelFilter> set = new ArrayList<>();
        for (int i = 0; i <= WebhookTargetsIndex.MAX_FILTERS_PER_SET; i++)
            set.add(ChannelFilter.builder().intensity(SeismicIntensity.values()[i]).eewAlert(i % 2 == 0).build());
        DeliveryPartition partition = snapshot.getPartitionedByWebhookMatchingAny(set);
        assertThat(partition.webhookSenderTargets()).isNull();
        assertThat(snapshot.preSerializedSelections()).isZero();
        Map<Long, DeliveryTarget> union = new HashMap<>();
        for (ChannelFilter filter : set)
            union.putAll(snapshot.getPartitionedByWebhook(filter).webhook());
        assertThat(partition.webhook()).isEqualTo(union);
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
            assertThat(urls).hasSize(batch.targetCount()).isNotEmpty().hasSizeLessThanOrEqualTo(maxTargets);
            for (int i = 0; i < urls.size(); i++) {
                DeliveryTarget target = webhook.get(batch.targetId(i));
                assertThat(target).isNotNull();
                assertThat(target.lang()).isEqualTo(batch.lang());
                assertThat(urls.get(i)).isEqualTo(target.webhookUrl());
                seen.add(target.targetId());
            }
        }
        assertThat(seen).containsExactlyInAnyOrderElementsOf(webhook.keySet());
    }

    @Test
    void batchesShareTheTargetIdArrayInsteadOfCopyingIt() {
        DeliverySnapshot snapshot = randomSnapshot(2, 300);
        List<WebhookSenderBatch> batches = snapshot.getPartitionedByWebhook(EEWFilterClassifier.classifyTsunami())
                .webhookSenderTargets().batches(7);
        Map<String, List<WebhookSenderBatch>> byLang = batches.stream().collect(Collectors.groupingBy(WebhookSenderBatch::lang));
        for (List<WebhookSenderBatch> langBatches : byLang.values()) {
            // One array per language bucket, covered by consecutive ranges.
            long[] ids = langBatches.getFirst().ids();
            int expectedFrom = 0;
            for (WebhookSenderBatch batch : langBatches) {
                assertThat(batch.ids()).isSameAs(ids);
                assertThat(batch.idsFrom()).isEqualTo(expectedFrom);
                expectedFrom = batch.idsTo();
            }
        }
        WebhookSenderBatch batch = batches.getFirst();
        assertThatThrownBy(() -> batch.targetId(batch.targetCount())).isInstanceOf(IndexOutOfBoundsException.class);
    }

    @Test
    void reusingAFiltersBuilderDoesNotChangeItsLazyFallbackTargets() {
        DeliverySnapshot snapshot = randomSnapshot(4, 300);
        ChannelFilter.Builder builder = ChannelFilter.builder().quakeInfo(true).intensity(SeismicIntensity.FOUR);
        DeliveryPartition partition = snapshot.getPartitionedByWebhook(builder.build());

        builder.quakeInfo(false).tsunami(true).intensity(SeismicIntensity.ONE).build();

        // The map built for a fallback still holds exactly the pre-serialized targets.
        assertBatchesCover(partition.webhookSenderTargets().batches(250), partition.webhook(), 250);
    }

    @Test
    void webhookTargetsAreLookedUpWithoutBuildingTheMap() {
        DeliverySnapshot snapshot = randomSnapshot(5, 300);
        ChannelFilter filter = EEWFilterClassifier.classifyEEW(true, true, SeismicIntensity.FIVE_MINUS);
        DeliveryPartition partition = spy(snapshot.getPartitionedByWebhook(filter));

        List<WebhookSenderBatch> batches = partition.webhookSenderTargets().batches(7);
        List<DeliveryTarget> lookedUp = new ArrayList<>();
        for (WebhookSenderBatch batch : batches)
            for (int i = 0; i < batch.targetCount(); i++)
                lookedUp.add(partition.webhookTarget(batch.targetId(i)));
        verify(partition, never()).webhook();

        assertThat(lookedUp).doesNotContainNull()
                .containsExactlyInAnyOrderElementsOf(snapshot.getPartitionedByWebhook(filter).webhook().values());
        assertThat(partition.webhookTarget(-1L)).isNull();
    }

    /**
     * A lookup by ID gives the same answer before and after the webhook map is built, for every ID of the snapshot:
     * IDs the filters do not select (other kinds, below the intensity threshold, direct channels) are {@code null}.
     */
    @Test
    void webhookTargetAppliesTheFiltersBeforeAndAfterTheMapIsBuilt() {
        DeliverySnapshot snapshot = randomSnapshot(7, 300);
        List<List<ChannelFilter>> sets = new ArrayList<>(filters().stream().map(List::of).toList());
        sets.add(EEWFilterClassifier.classifyDmdataCancellation(
                new net.teamfruit.eewbot.entity.dmdata.DmdataEEWUpdate.DeliveryHistory(SeismicIntensity.FIVE_MINUS, SeismicIntensity.THREE)));
        for (List<ChannelFilter> set : sets) {
            DeliveryPartition partition = snapshot.getPartitionedByWebhookMatchingAny(set);
            assertThat(partition.webhookSenderTargets()).isNotNull();
            List<DeliveryTarget> before = new ArrayList<>();
            for (long id = -1; id <= snapshot.size(); id++)
                before.add(partition.webhookTarget(id));
            Map<Long, DeliveryTarget> webhook = partition.webhook();
            for (long id = -1; id <= snapshot.size(); id++) {
                assertThat(before.get((int) id + 1)).as("set %s, id %d", set, id)
                        .isEqualTo(partition.webhookTarget(id)).isEqualTo(webhook.get(id));
            }
        }
    }

    @Test
    void indexRequiresChannelsSortedByMinimumIntensity() {
        DeliverySnapshot.DeliveryChannel strong = new DeliverySnapshot.DeliveryChannel(1L, 1L, null, null, true, false, false, false, false,
                SeismicIntensity.SEVEN, "ja_jp", ChannelWebhook.of(1L, "a"));
        DeliverySnapshot.DeliveryChannel weak = new DeliverySnapshot.DeliveryChannel(2L, 2L, null, null, true, false, false, false, false,
                SeismicIntensity.ONE, "ja_jp", ChannelWebhook.of(2L, "b"));
        DeliverySnapshot.DeliveryChannel none = new DeliverySnapshot.DeliveryChannel(3L, 3L, null, null, true, false, false, false, false,
                null, "ja_jp", ChannelWebhook.of(3L, "c"));

        new WebhookTargetsIndex(new DeliverySnapshot.DeliveryChannel[]{weak, strong, none});
        assertThatThrownBy(() -> new WebhookTargetsIndex(new DeliverySnapshot.DeliveryChannel[]{strong, weak}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WebhookTargetsIndex(new DeliverySnapshot.DeliveryChannel[]{none, weak}))
                .isInstanceOf(IllegalArgumentException.class);

        // The snapshot sorts channels given in any order, keeping the right targets per channel.
        DeliverySnapshot snapshot = new DeliverySnapshot(1L, List.of(none, strong, weak));
        DeliveryPartition partition = snapshot.getPartitionedByWebhook(ChannelFilter.builder().eewAlert(true).intensity(SeismicIntensity.FOUR).build());
        assertThat(partition.webhook()).containsOnlyKeys(2L);
        assertThat(partition.webhook().get(2L).webhookUrl()).isEqualTo(weak.webhook().getUrl());
        assertBatchesCover(partition.webhookSenderTargets().batches(250), partition.webhook(), 250);
    }

    @Test
    void webhookMapIsBuiltOnlyWhenAskedFor() {
        AtomicInteger builds = new AtomicInteger();
        Map<Long, DeliveryTarget> map = Map.of(1L, new DeliveryTarget(1L, "ja_jp", "https://discord.com/api/webhooks/1/a"));
        DeliveryPartition partition = new DeliveryPartition(() -> {
            builds.incrementAndGet();
            return map;
        }, Map.of(), WebhookSenderTargets.of(map), map::get);

        assertThat(partition.webhookCount()).isEqualTo(1);
        assertThat(partition.webhookLanguages()).containsExactly("ja_jp");
        assertThat(partition.webhookTarget(1L)).isEqualTo(map.get(1L));
        assertThat(builds).hasValue(0);
        assertThat(partition.webhook()).isEqualTo(map);
        assertThat(partition.webhook()).isEqualTo(map);
        assertThat(builds).hasValue(1);
    }

    @Test
    void filtersDifferingOnlyInIntensityShareOneSelection() {
        DeliverySnapshot snapshot = randomSnapshot(1, 50);
        for (SeismicIntensity intensity : SeismicIntensity.values()) {
            snapshot.getPartitionedByWebhook(EEWFilterClassifier.classifyEEW(true, false, intensity));
        }
        snapshot.getPartitionedByWebhook(ChannelFilter.builder().eewAlert(true).eewDecimation(false).build());
        assertThat(snapshot.preSerializedSelections()).isEqualTo(1);
    }

    @Test
    void warmUpBuildsSelectionsAheadOfDelivery() {
        DeliverySnapshot snapshot = randomSnapshot(1, 50);
        snapshot.warmUp(List.of(EEWFilterClassifier.classifyTsunami(), EEWFilterClassifier.classifyQuakeInfo(null)));
        assertThat(snapshot.preSerializedSelections()).isEqualTo(2);
        snapshot.getPartitionedByWebhook(EEWFilterClassifier.classifyQuakeInfo(SeismicIntensity.THREE));
        assertThat(snapshot.preSerializedSelections()).isEqualTo(2);
    }

    /**
     * URLs encoded during warm-up are shared by its selections but not kept: the index holds only the selections,
     * and selections built later encode their URLs to the same bytes.
     */
    @Test
    void encodedUrlsAreNotKeptAfterWarmUp() {
        for (java.lang.reflect.Field field : WebhookTargetsIndex.class.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(field.getModifiers()))
                continue;
            assertThat(field.getName()).as("instance fields of the index").isIn("webhookChannels", "selections");
        }

        List<List<ChannelFilter>> sets = filters().stream().map(List::of).collect(Collectors.toList());
        sets.add(EEWFilterClassifier.classifyDmdataCancellation(
                new net.teamfruit.eewbot.entity.dmdata.DmdataEEWUpdate.DeliveryHistory(SeismicIntensity.THREE, SeismicIntensity.FOUR)));
        DeliverySnapshot warmed = randomSnapshot(5, 300);
        warmed.warmUpFilterSets(sets);
        DeliverySnapshot lazy = randomSnapshot(5, 300);
        for (List<ChannelFilter> set : sets) {
            List<WebhookSenderBatch> expected = lazy.getPartitionedByWebhookMatchingAny(set).webhookSenderTargets().batches(250);
            List<WebhookSenderBatch> actual = warmed.getPartitionedByWebhookMatchingAny(set).webhookSenderTargets().batches(250);
            assertThat(actual.stream().map(WebhookTargetsIndexTest::decode).toList())
                    .isEqualTo(expected.stream().map(WebhookTargetsIndexTest::decode).toList());
        }
    }

    @Test
    void unservedFiltersFallBackToTheGenericEncoder() {
        DeliverySnapshot snapshot = randomSnapshot(1, 50);
        assertThat(snapshot.getPartitionedByWebhook(null).webhookSenderTargets()).isNull();

        for (long id = 0; id < WebhookTargetsIndex.MAX_SELECTIONS; id++) {
            assertThat(snapshot.getPartitionedByWebhook(ChannelFilter.builder().channelId(id).build()).webhookSenderTargets()).isNotNull();
        }
        // Past the bound, new selections are not memoized; known ones still are.
        assertThat(snapshot.getPartitionedByWebhook(ChannelFilter.builder().channelId(-1L).build()).webhookSenderTargets()).isNull();
        assertThat(snapshot.getPartitionedByWebhook(ChannelFilter.builder().channelId(0L).build()).webhookSenderTargets()).isNotNull();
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
