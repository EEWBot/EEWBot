package net.teamfruit.eewbot.registry.destination.delivery;

import net.teamfruit.eewbot.Log;
import net.teamfruit.eewbot.registry.destination.DestinationConfigSource;
import net.teamfruit.eewbot.registry.destination.DestinationDeliveryRegistry;
import net.teamfruit.eewbot.registry.destination.model.ChannelFilter;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Delivery registry backed by an immutable in-memory snapshot.
 * All reads are zero-DB-access. Snapshot is reloaded asynchronously when notified.
 */
public class SnapshotDeliveryRegistry implements DestinationDeliveryRegistry {

    private final DestinationConfigSource configSource;
    private final ExecutorService reloadExecutor;
    private final AtomicReference<DeliverySnapshot> snapshotRef;
    private final AtomicBoolean reloadScheduled = new AtomicBoolean(false);
    /**
     * Filter sets delivery has used, one per list of selection keys: a reloaded snapshot pre-serializes their targets before it
     * goes live, so nothing has to list the kinds of information being delivered.
     */
    private final Map<List<ChannelFilter.SelectionKey>, List<ChannelFilter>> deliveredFilterSets = new ConcurrentHashMap<>();

    public SnapshotDeliveryRegistry(
            DestinationConfigSource configSource,
            ExecutorService reloadExecutor
    ) {
        this.configSource = configSource;
        this.reloadExecutor = reloadExecutor;
        this.snapshotRef = new AtomicReference<>();
    }

    /**
     * Initialize the snapshot. Must be called before using delivery path methods.
     * Blocks until snapshot is loaded. Throws exception on failure (fail-fast).
     */
    public void initializeSnapshot() {
        Log.logger.info("Initializing delivery snapshot...");
        DeliverySnapshot snapshot = this.configSource.loadSnapshot();
        snapshot.warmUpFilterSets(this.deliveredFilterSets.values());
        this.snapshotRef.set(snapshot);
        Log.logger.info("Delivery snapshot initialized: {} channels, revision {}",
                snapshot.size(), snapshot.getRevision());
    }

    /**
     * Treat the given filters as already delivered: every snapshot, starting with the one
     * {@link #initializeSnapshot()} loads, pre-serializes their targets before it goes live.
     * Call before {@link #initializeSnapshot()} so the first delivery after startup is already warm.
     */
    public void warmUpFilters(Collection<ChannelFilter> filters) {
        warmUpFilterSets(filters.stream().map(List::of).toList());
    }

    /**
     * Like {@link #warmUpFilters}, for the filter sets of {@link #getDeliveryChannelsMatchingAny}.
     */
    public void warmUpFilterSets(Collection<List<ChannelFilter>> filterSets) {
        for (List<ChannelFilter> filters : filterSets)
            rememberDeliveredFilters(filters);
    }

    private void rememberDeliveredFilters(List<ChannelFilter> filters) {
        if (filters.isEmpty() || filters.size() > WebhookTargetsIndex.MAX_FILTERS_PER_SET
                || filters.stream().anyMatch(java.util.Objects::isNull) || this.deliveredFilterSets.size() >= WebhookTargetsIndex.MAX_SELECTIONS)
            return;
        List<ChannelFilter.SelectionKey> key = filters.stream().map(ChannelFilter::selectionKey).toList();
        this.deliveredFilterSets.putIfAbsent(key, List.copyOf(filters));
    }

    /**
     * Get the current snapshot (for RevisionPoller).
     */
    public DeliverySnapshot getSnapshot() {
        return this.snapshotRef.get();
    }

    /**
     * Request a snapshot reload. Coalesces multiple requests into one.
     * Used by committed management writes and RevisionPoller.
     */
    public void requestReload() {
        if (this.reloadScheduled.compareAndSet(false, true)) {
            try {
                this.reloadExecutor.execute(this::reloadTask);
            } catch (RejectedExecutionException e) {
                this.reloadScheduled.set(false);
                Log.logger.debug("Snapshot reload skipped (executor shut down)");
            }
        }
    }

    private void reloadTask() {
        try {
            reloadSnapshotLoop();
        } catch (Exception e) {
            Log.logger.error("Error reloading snapshot", e);
            return; // Retry on the next poll; a failed load must not schedule a hot retry loop.
        } finally {
            this.reloadScheduled.set(false);
        }
        // Check if another reload is needed after completion
        try {
            long latest = this.configSource.getRevision();
            DeliverySnapshot cur = this.snapshotRef.get();
            if (cur == null || cur.getRevision() != latest) {
                requestReload();
            }
        } catch (Exception e) {
            Log.logger.error("Error checking revision after reload", e);
        }
    }

    private void reloadSnapshotLoop() {
        DeliverySnapshot current = this.snapshotRef.get();
        DeliverySnapshot loaded = this.configSource.loadSnapshot();
        if (current != null && current.getRevision() == loaded.getRevision()) {
            return; // Already up to date
        }
        loaded.warmUpFilterSets(this.deliveredFilterSets.values());
        this.snapshotRef.set(loaded);
        Log.logger.debug("Snapshot reloaded: {} channels, revision {}",
                loaded.size(), loaded.getRevision());
    }

    // ========================================
    // Delivery path methods - use snapshot only
    // ========================================

    @Override
    public DeliveryPartition getDeliveryChannels(ChannelFilter filter) {
        DeliverySnapshot snapshot = this.snapshotRef.get();
        if (snapshot == null) {
            throw new IllegalStateException("Snapshot not initialized. Call initializeSnapshot() first.");
        }
        if (filter != null)
            rememberDeliveredFilters(List.of(filter));
        return snapshot.getPartitionedByWebhook(filter);
    }

    /**
     * Reads one snapshot for all the filters: each channel appears once, through one transport, and the partition
     * keeps the pre-serialized webhook-sender targets of the whole set.
     */
    @Override
    public DeliveryPartition getDeliveryChannelsMatchingAny(List<ChannelFilter> filters) {
        DeliverySnapshot snapshot = this.snapshotRef.get();
        if (snapshot == null) {
            throw new IllegalStateException("Snapshot not initialized. Call initializeSnapshot() first.");
        }
        rememberDeliveredFilters(filters);
        return snapshot.getPartitionedByWebhookMatchingAny(filters);
    }
}
