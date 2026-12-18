package net.teamfruit.eewbot.registry.destination.delivery;

import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.Objects;

/**
 * webhook有無で分割された配信先。
 *
 * @param webhook              webhook 付き配信先（targetId → DeliveryTarget）
 * @param direct               webhook 無し（direct送信）の配信先（targetId → DeliveryTarget）
 * @param webhookSenderTargets {@code webhook} の URL を webhook-sender 向けに事前シリアライズしたもの。
 *                             スナップショットが対応していないフィルタでは {@code null}
 */
public record DeliveryPartition(
        Map<Long, DeliveryTarget> webhook,
        Map<Long, DeliveryTarget> direct,
        @Nullable WebhookSenderTargets webhookSenderTargets
) {

    public DeliveryPartition(Map<Long, DeliveryTarget> webhook, Map<Long, DeliveryTarget> direct) {
        this(webhook, direct, null);
    }

    // webhookSenderTargets is derived from webhook, so it does not take part in equality.
    @Override
    public boolean equals(Object o) {
        return o instanceof DeliveryPartition that
                && this.webhook.equals(that.webhook) && this.direct.equals(that.direct);
    }

    @Override
    public int hashCode() {
        return Objects.hash(this.webhook, this.direct);
    }
}
