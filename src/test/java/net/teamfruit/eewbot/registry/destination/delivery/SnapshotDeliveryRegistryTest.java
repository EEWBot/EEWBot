package net.teamfruit.eewbot.registry.destination.delivery;

import net.teamfruit.eewbot.EEWFilterClassifier;
import net.teamfruit.eewbot.entity.SeismicIntensity;
import net.teamfruit.eewbot.entity.dmdata.DmdataEEWUpdate;
import net.teamfruit.eewbot.registry.destination.model.ChannelWebhook;
import net.teamfruit.eewbot.registry.destination.DestinationConfigSource;
import net.teamfruit.eewbot.registry.destination.model.ChannelFilter;
import org.junit.jupiter.api.*;

import java.util.List;
import java.util.Map;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SnapshotDeliveryRegistryTest {

    @Test
    void deliveryDoesNotReadSourceAfterInitialization() {
        DestinationConfigSource source = mock(DestinationConfigSource.class);
        when(source.loadSnapshot()).thenReturn(new DeliverySnapshot(1, List.of(simpleDc(1))));
        SnapshotDeliveryRegistry registry = new SnapshotDeliveryRegistry(source, this.reloadExecutor);
        registry.initializeSnapshot();
        clearInvocations(source);

        for (int i = 0; i < 100; i++) {
            assertThat(registry.getDeliveryChannels(ChannelFilter.builder().eewAlert(true).build()).direct())
                    .containsOnlyKeys(1L);
        }

        verifyNoInteractions(source);
    }

    /**
     * An EEW cancellation matching two filters is delivered from the pre-serialized targets of the set, warmed at
     * startup, like a delivery with one filter: no map of webhook channels is built.
     */
    @Test
    void twoFilterCancellationUsesThePreSerializedTargets() {
        ChannelWebhook webhook = ChannelWebhook.of(1000L, "tok");
        DeliverySnapshot snapshot = new DeliverySnapshot(1, List.of(
                // alert only, prediction only, both, and neither
                new DeliverySnapshot.DeliveryChannel(1, 1, null, null, true, false, false, false, false, SeismicIntensity.FIVE_MINUS, "ja_jp", webhook),
                new DeliverySnapshot.DeliveryChannel(2, 2, null, null, false, true, false, false, false, SeismicIntensity.ONE, "en_us", webhook),
                new DeliverySnapshot.DeliveryChannel(3, 3, null, null, true, true, false, false, false, SeismicIntensity.SEVEN, "ja_jp", webhook),
                new DeliverySnapshot.DeliveryChannel(4, 4, null, null, false, false, true, true, true, SeismicIntensity.ONE, "ja_jp", webhook),
                new DeliverySnapshot.DeliveryChannel(5, 5, null, null, true, false, false, false, false, SeismicIntensity.ONE, "ja_jp", null)));
        DestinationConfigSource source = mock(DestinationConfigSource.class);
        when(source.loadSnapshot()).thenReturn(snapshot);
        SnapshotDeliveryRegistry registry = new SnapshotDeliveryRegistry(source, this.reloadExecutor);
        registry.warmUpFilterSets(List.of(EEWFilterClassifier.classifyDmdataCancellation(
                new DmdataEEWUpdate.DeliveryHistory(SeismicIntensity.ONE, SeismicIntensity.ONE))));
        registry.initializeSnapshot();
        int warmed = registry.getSnapshot().preSerializedSelections();

        List<ChannelFilter> cancellation = EEWFilterClassifier.classifyDmdataCancellation(
                new DmdataEEWUpdate.DeliveryHistory(SeismicIntensity.FIVE_MINUS, SeismicIntensity.THREE));
        assertThat(cancellation).hasSize(2);
        DeliveryPartition partition = registry.getDeliveryChannelsMatchingAny(cancellation);

        assertThat(registry.getSnapshot().preSerializedSelections()).isEqualTo(warmed);
        assertThat(partition.webhookSenderTargets()).isNotNull();
        List<Long> ids = new java.util.ArrayList<>();
        for (WebhookSenderBatch batch : partition.webhookSenderTargets().batches(250)) {
            for (int i = 0; i < batch.targetCount(); i++)
                ids.add(batch.targetId(i));
        }
        Map<Long, DeliveryTarget> expected = new java.util.HashMap<>();
        for (ChannelFilter filter : cancellation)
            expected.putAll(snapshot.getPartitionedByWebhook(filter).webhook());
        assertThat(expected).containsOnlyKeys(1L, 2L);
        assertThat(ids).containsExactlyInAnyOrderElementsOf(expected.keySet());
        assertThat(partition.direct()).containsOnlyKeys(5L);
    }

    @Test
    void failedInitialLoadFailsFast() {
        DestinationConfigSource source = mock(DestinationConfigSource.class);
        when(source.loadSnapshot()).thenThrow(new IllegalStateException("unavailable"));
        SnapshotDeliveryRegistry registry = new SnapshotDeliveryRegistry(source, this.reloadExecutor);

        assertThatThrownBy(registry::initializeSnapshot).isInstanceOf(IllegalStateException.class);
        assertThat(registry.getSnapshot()).isNull();
    }

    @Test
    void failedReloadRetainsSnapshotAndLaterReloadRecovers() {
        DestinationConfigSource source = mock(DestinationConfigSource.class);
        DeliverySnapshot old = new DeliverySnapshot(1, List.of(simpleDc(1)));
        DeliverySnapshot updated = new DeliverySnapshot(2, List.of(simpleDc(2)));
        when(source.loadSnapshot()).thenReturn(old)
                .thenThrow(new IllegalStateException("unavailable"))
                .thenReturn(updated);
        when(source.getRevision()).thenReturn(2L);
        ExecutorService executor = mock(ExecutorService.class);
        Queue<Runnable> tasks = new ArrayDeque<>();
        doAnswer(call -> tasks.add(call.getArgument(0))).when(executor).execute(any(Runnable.class));
        SnapshotDeliveryRegistry registry = new SnapshotDeliveryRegistry(source, executor);
        registry.initializeSnapshot();

        registry.requestReload();
        tasks.remove().run();
        assertThat(registry.getSnapshot()).isSameAs(old);
        assertThat(registry.getDeliveryChannels(null).direct()).containsOnlyKeys(1L);

        assertThat(tasks).isEmpty();
        registry.requestReload(); // A later poll retries; failure itself must not spin.
        tasks.remove().run();
        assertThat(registry.getSnapshot()).isSameAs(updated);
        assertThat(registry.getDeliveryChannels(null).direct()).containsOnlyKeys(2L);
        assertThat(tasks).isEmpty();
    }

    @Test
    void postReloadCheckAlsoDetectsRestoreToLowerRevision() {
        DestinationConfigSource source = mock(DestinationConfigSource.class);
        when(source.loadSnapshot()).thenReturn(new DeliverySnapshot(10, List.of(simpleDc(1))),
                new DeliverySnapshot(11, List.of(simpleDc(2))), new DeliverySnapshot(0, List.of()));
        when(source.getRevision()).thenReturn(0L);
        ExecutorService executor = mock(ExecutorService.class);
        Queue<Runnable> tasks = new ArrayDeque<>();
        doAnswer(call -> tasks.add(call.getArgument(0))).when(executor).execute(any(Runnable.class));
        SnapshotDeliveryRegistry registry = new SnapshotDeliveryRegistry(source, executor);
        registry.initializeSnapshot();
        registry.requestReload();
        tasks.remove().run();
        assertThat(registry.getSnapshot().getRevision()).isEqualTo(11);
        assertThat(tasks).hasSize(1);
        tasks.remove().run();
        assertThat(registry.getSnapshot().getRevision()).isZero();
        assertThat(registry.getSnapshot().size()).isZero();
        assertThat(tasks).isEmpty();
    }

    private ExecutorService reloadExecutor;

    @BeforeEach
    void setUp() {
        this.reloadExecutor = Executors.newSingleThreadExecutor();
    }

    @AfterEach
    void tearDown() {
        this.reloadExecutor.shutdownNow();
    }

    private static DeliverySnapshot.DeliveryChannel simpleDc(long targetId) {
        return new DeliverySnapshot.DeliveryChannel(
                targetId, targetId, null, null,
                true, false, false, false, false,
                SeismicIntensity.ONE, "ja_jp", null
        );
    }

    /**
     * Snapshot supplier that delegates to a Supplier.
     */
    private static class TestSnapshotLoader implements Supplier<DeliverySnapshot> {
        private final Supplier<DeliverySnapshot> supplier;

        TestSnapshotLoader(Supplier<DeliverySnapshot> supplier) {
            this.supplier = supplier;
        }

        @Override
        public DeliverySnapshot get() {
            return this.supplier.get();
        }
    }

    /**
     * Revision stub that doesn't need a database.
     */
    private static class StubRevisionStore {
        private volatile long revision;

        StubRevisionStore(long initialRevision) {
            this.revision = initialRevision;
        }

        public long getRevision() {
            return this.revision;
        }

        void setRevision(long revision) {
            this.revision = revision;
        }
    }

    @Nested
    @DisplayName("getDeliveryChannels() before initialization")
    class BeforeInitTests {

        @Test
        @DisplayName("should throw IllegalStateException when snapshot is not initialized")
        void throwsBeforeInit() {
            TestSnapshotLoader loader = new TestSnapshotLoader(() -> new DeliverySnapshot(1L, List.of()));
            StubRevisionStore revisionStore = new StubRevisionStore(0L);

            SnapshotDeliveryRegistry registry = new SnapshotDeliveryRegistry(new FakeDestinationConfigSource(loader, revisionStore::getRevision), reloadExecutor);

            assertThatThrownBy(() -> registry.getDeliveryChannels(ChannelFilter.builder().build()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Snapshot not initialized");
        }
    }

    @Nested
    @DisplayName("initializeSnapshot()")
    class InitTests {

        @Test
        @DisplayName("should load snapshot and make getDeliveryChannels() work")
        void initializeAndQuery() {
            TestSnapshotLoader loader = new TestSnapshotLoader(
                    () -> new DeliverySnapshot(1L, List.of(simpleDc(10L), simpleDc(20L))));
            StubRevisionStore revisionStore = new StubRevisionStore(1L);

            SnapshotDeliveryRegistry registry = new SnapshotDeliveryRegistry(new FakeDestinationConfigSource(loader, revisionStore::getRevision), reloadExecutor);
            registry.initializeSnapshot();

            DeliveryPartition partition = registry.getDeliveryChannels(ChannelFilter.builder().build());
            assertThat(partition.direct()).hasSize(2);
        }

        @Test
        @DisplayName("getSnapshot() should return loaded snapshot after init")
        void getSnapshotAfterInit() {
            TestSnapshotLoader loader = new TestSnapshotLoader(
                    () -> new DeliverySnapshot(5L, List.of(simpleDc(1L))));
            StubRevisionStore revisionStore = new StubRevisionStore(5L);

            SnapshotDeliveryRegistry registry = new SnapshotDeliveryRegistry(new FakeDestinationConfigSource(loader, revisionStore::getRevision), reloadExecutor);
            registry.initializeSnapshot();

            assertThat(registry.getSnapshot()).isNotNull();
            assertThat(registry.getSnapshot().getRevision()).isEqualTo(5L);
            assertThat(registry.getSnapshot().size()).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("requestReload()")
    class ReloadTests {

        @Test
        @DisplayName("filters registered before initialization are warm in the first snapshot")
        void warmUpFiltersBeforeInitialization() {
            TestSnapshotLoader loader = new TestSnapshotLoader(() -> new DeliverySnapshot(1L, List.of(simpleDc(1))));
            SnapshotDeliveryRegistry registry = new SnapshotDeliveryRegistry(new FakeDestinationConfigSource(loader, () -> 1L), reloadExecutor);
            registry.warmUpFilters(List.of(
                    ChannelFilter.builder().tsunami(true).build(),
                    ChannelFilter.builder().eewAlert(true).intensity(SeismicIntensity.ONE).build()));
            registry.initializeSnapshot();

            assertThat(registry.getSnapshot().preSerializedSelections()).isEqualTo(2);
            registry.getDeliveryChannels(ChannelFilter.builder().eewAlert(true).intensity(SeismicIntensity.SEVEN).build());
            assertThat(registry.getSnapshot().preSerializedSelections()).isEqualTo(2);
        }

        @Test
        @DisplayName("a reloaded snapshot pre-serializes the targets of filters already delivered")
        void reloadWarmsUpDeliveredFilters() throws Exception {
            StubRevisionStore revisionStore = new StubRevisionStore(1L);
            TestSnapshotLoader loader = new TestSnapshotLoader(() -> new DeliverySnapshot(revisionStore.getRevision(), List.of(simpleDc(1))));
            SnapshotDeliveryRegistry registry = new SnapshotDeliveryRegistry(new FakeDestinationConfigSource(loader, revisionStore::getRevision), reloadExecutor);
            registry.initializeSnapshot();
            registry.getDeliveryChannels(ChannelFilter.builder().tsunami(true).build());
            registry.getDeliveryChannelsMatchingAny(List.of(
                    ChannelFilter.builder().eewAlert(true).intensity(SeismicIntensity.THREE).build(),
                    ChannelFilter.builder().eewAlert(true).intensity(SeismicIntensity.FIVE_PLUS).build()));

            revisionStore.setRevision(2L);
            registry.requestReload();
            long deadline = System.currentTimeMillis() + 5000;
            while (registry.getSnapshot().getRevision() < 2L && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }

            assertThat(registry.getSnapshot().getRevision()).isEqualTo(2L);
            assertThat(registry.getSnapshot().preSerializedSelections()).isEqualTo(2);
        }

        @Test
        @DisplayName("should reload snapshot when revision changes")
        void reloadOnRevisionChange() throws Exception {
            CountDownLatch reloadDone = new CountDownLatch(1);
            AtomicInteger loadCount = new AtomicInteger(0);
            StubRevisionStore revisionStore = new StubRevisionStore(1L);

            TestSnapshotLoader loader = new TestSnapshotLoader(() -> {
                int count = loadCount.incrementAndGet();
                long rev = revisionStore.getRevision();
                if (rev == 2L) {
                    reloadDone.countDown();
                }
                return new DeliverySnapshot(rev, List.of(simpleDc(count)));
            });

            SnapshotDeliveryRegistry registry = new SnapshotDeliveryRegistry(new FakeDestinationConfigSource(loader, revisionStore::getRevision), reloadExecutor);
            registry.initializeSnapshot();

            assertThat(registry.getSnapshot().getRevision()).isEqualTo(1L);

            // Simulate revision change and request reload
            revisionStore.setRevision(2L);
            registry.requestReload();

            // Wait for async reload
            assertThat(reloadDone.await(5, TimeUnit.SECONDS)).isTrue();

            // snapshotRef update may lag behind loader return; poll briefly
            long deadline = System.currentTimeMillis() + 2000;
            while (registry.getSnapshot().getRevision() < 2L && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertThat(registry.getSnapshot().getRevision()).isEqualTo(2L);
        }

        @Test
        @DisplayName("should coalesce multiple reload requests into fewer loads")
        void coalesceReloads() throws Exception {
            CountDownLatch loadStarted = new CountDownLatch(1);
            CountDownLatch proceedLoad = new CountDownLatch(1);
            CountDownLatch allDone = new CountDownLatch(1);
            AtomicInteger loadCount = new AtomicInteger(0);
            StubRevisionStore revisionStore = new StubRevisionStore(1L);

            TestSnapshotLoader loader = new TestSnapshotLoader(() -> {
                int count = loadCount.incrementAndGet();
                if (count == 2) {
                    // Block the second load to allow coalescing test
                    loadStarted.countDown();
                    try {
                        proceedLoad.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                DeliverySnapshot snapshot = new DeliverySnapshot(revisionStore.getRevision(), List.of());
                // Signal completion once we've processed beyond the blocked load
                if (count > 2) {
                    allDone.countDown();
                }
                return snapshot;
            });

            SnapshotDeliveryRegistry registry = new SnapshotDeliveryRegistry(new FakeDestinationConfigSource(loader, revisionStore::getRevision), reloadExecutor);
            registry.initializeSnapshot(); // loadCount = 1

            // Trigger first reload (will block in loader)
            revisionStore.setRevision(2L);
            registry.requestReload();

            // Wait for reload to be in progress
            loadStarted.await(5, TimeUnit.SECONDS);

            // Fire multiple reload requests while first is in progress
            // These should be coalesced since reloadScheduled is already true
            registry.requestReload();
            registry.requestReload();
            registry.requestReload();

            // Let the blocked load complete
            proceedLoad.countDown();

            // Wait for coalesced reloads to finish
            allDone.await(5, TimeUnit.SECONDS);
            // Small delay to let any additional loads settle
            Thread.sleep(100);

            // loadCount should be much less than 1 (init) + 1 (first reload) + 3 (all requests) = 5
            // Due to coalescing, extra requests are merged. Post-reload revision check
            // may trigger at most 1 more reload, so we expect <= 4 loads total
            assertThat(loadCount.get()).isLessThanOrEqualTo(4);
        }

        @Test
        @DisplayName("should not throw when executor is shut down")
        void requestReload_executorShutDown() {
            reloadExecutor.shutdownNow();
            StubRevisionStore revisionStore = new StubRevisionStore(1L);
            TestSnapshotLoader loader = new TestSnapshotLoader(() -> new DeliverySnapshot(1L, List.of()));
            SnapshotDeliveryRegistry registry = new SnapshotDeliveryRegistry(new FakeDestinationConfigSource(loader, revisionStore::getRevision), reloadExecutor);

            assertThatCode(() -> registry.requestReload()).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("should not update snapshot if loaded revision is unchanged")
        void skipReloadWhenUpToDate() throws Exception {
            AtomicInteger loadCount = new AtomicInteger(0);
            StubRevisionStore revisionStore = new StubRevisionStore(1L);

            TestSnapshotLoader loader = new TestSnapshotLoader(() -> {
                loadCount.incrementAndGet();
                return new DeliverySnapshot(1L, List.of(simpleDc(1L)));
            });

            SnapshotDeliveryRegistry registry = new SnapshotDeliveryRegistry(new FakeDestinationConfigSource(loader, revisionStore::getRevision), reloadExecutor);
            registry.initializeSnapshot();

            // Request reload without changing revision - snapshot should not change
            registry.requestReload();

            // Wait for async reload to complete
            Thread.sleep(200);

            assertThat(registry.getSnapshot().getRevision()).isEqualTo(1L);
        }
    }
}
