package net.teamfruit.eewbot.registry.destination.delivery;

import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongFunction;
import java.util.function.Supplier;

/**
 * webhook有無で分割された配信先。
 * <p>
 * スナップショット由来のものは webhook 側を {@link WebhookSenderTargets} として持ち、
 * {@code targetId → DeliveryTarget} の Map は {@link #webhook()} が初めて呼ばれたとき（webhook-sender が使えない、
 * または失敗してフォールバックするとき）にだけ作る。件数と言語は Map を作らずに得られる。
 */
public final class DeliveryPartition {

    private final Map<Long, DeliveryTarget> direct;
    private final @Nullable WebhookSenderTargets webhookSenderTargets;
    private final @Nullable LongFunction<DeliveryTarget> webhookTargetLookup;
    private @Nullable Supplier<Map<Long, DeliveryTarget>> webhookSupplier;
    private volatile @Nullable Map<Long, DeliveryTarget> webhook;

    /**
     * @param webhook webhook 付き配信先（targetId → DeliveryTarget）
     * @param direct  webhook 無し（direct送信）の配信先（targetId → DeliveryTarget）
     */
    public DeliveryPartition(Map<Long, DeliveryTarget> webhook, Map<Long, DeliveryTarget> direct) {
        this.webhook = Objects.requireNonNull(webhook);
        this.direct = Objects.requireNonNull(direct);
        this.webhookSenderTargets = null;
        this.webhookTargetLookup = null;
    }

    /**
     * @param webhook              builds the webhook targets on first use; must select exactly the targets of
     *                             {@code webhookSenderTargets}
     * @param webhookSenderTargets the same targets pre-serialized for webhook-sender
     * @param webhookTargetLookup  finds one target by ID without building the map; must return {@code null} for an
     *                             ID the map would not contain, so the answer does not depend on whether it is built
     */
    DeliveryPartition(Supplier<Map<Long, DeliveryTarget>> webhook, Map<Long, DeliveryTarget> direct,
                      WebhookSenderTargets webhookSenderTargets, LongFunction<DeliveryTarget> webhookTargetLookup) {
        this.webhookSupplier = Objects.requireNonNull(webhook);
        this.direct = Objects.requireNonNull(direct);
        this.webhookSenderTargets = Objects.requireNonNull(webhookSenderTargets);
        this.webhookTargetLookup = Objects.requireNonNull(webhookTargetLookup);
    }

    /**
     * webhook 付き配信先（targetId → DeliveryTarget）。スナップショット由来なら初回呼び出しで O(N) の構築が走る。
     */
    public Map<Long, DeliveryTarget> webhook() {
        Map<Long, DeliveryTarget> result = this.webhook;
        if (result == null) {
            synchronized (this) {
                result = this.webhook;
                if (result == null) {
                    result = Objects.requireNonNull(this.webhookSupplier.get());
                    this.webhook = result;
                    this.webhookSupplier = null;
                }
            }
        }
        return result;
    }

    /**
     * The webhook target with the given ID, as {@code webhook().get(targetId)} would return it: {@code null} for an ID
     * this partition does not select. Snapshot partitions look it up in the snapshot directly, applying the filters
     * to that one channel, so a fallback for a few failed batches does not build {@link #webhook()}.
     */
    public @Nullable DeliveryTarget webhookTarget(long targetId) {
        if (this.webhookTargetLookup != null && this.webhook == null)
            return this.webhookTargetLookup.apply(targetId);
        return webhook().get(targetId);
    }

    /**
     * webhook 無し（direct送信）の配信先（targetId → DeliveryTarget）。
     */
    public Map<Long, DeliveryTarget> direct() {
        return this.direct;
    }

    /**
     * webhook 付き配信先の URL を webhook-sender 向けに事前シリアライズしたもの。スナップショット由来でなければ {@code null}。
     */
    public @Nullable WebhookSenderTargets webhookSenderTargets() {
        return this.webhookSenderTargets;
    }

    /**
     * Number of webhook targets, without building {@link #webhook()} when pre-serialized targets are available.
     */
    public int webhookCount() {
        return this.webhookSenderTargets != null ? this.webhookSenderTargets.totalCount() : webhook().size();
    }

    /**
     * Languages of the webhook targets, without building {@link #webhook()} when pre-serialized targets are available.
     */
    public Set<String> webhookLanguages() {
        if (this.webhookSenderTargets != null)
            return this.webhookSenderTargets.languages();
        Set<String> langs = new java.util.HashSet<>();
        for (DeliveryTarget target : webhook().values())
            langs.add(target.lang());
        return langs;
    }

    // webhookSenderTargets is derived from webhook, so it does not take part in equality.
    @Override
    public boolean equals(Object o) {
        return o instanceof DeliveryPartition that
                && webhook().equals(that.webhook()) && this.direct.equals(that.direct);
    }

    @Override
    public int hashCode() {
        return Objects.hash(webhook(), this.direct);
    }

    @Override
    public String toString() {
        return "DeliveryPartition[webhook=" + webhook() + ", direct=" + this.direct + "]";
    }
}
