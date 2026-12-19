package net.teamfruit.eewbot.registry.destination;

import net.teamfruit.eewbot.registry.destination.delivery.DeliveryPartition;
import net.teamfruit.eewbot.registry.destination.delivery.DeliveryTarget;
import net.teamfruit.eewbot.registry.destination.model.ChannelFilter;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public interface DestinationDeliveryRegistry {

    DeliveryPartition getDeliveryChannels(ChannelFilter filter);

    default DeliveryPartition getDeliveryChannelsMatchingAny(List<ChannelFilter> filters) {
        // A single filter needs no union: keep its partition as is, with its pre-serialized webhook-sender targets
        // and its lazily built webhook map (e.g. a cancellation of an EEW sent only as a warning or a forecast).
        if (filters.size() == 1)
            return getDeliveryChannels(filters.getFirst());
        Map<Long, DeliveryTarget> webhook = new HashMap<>();
        Map<Long, DeliveryTarget> direct = new HashMap<>();
        for (ChannelFilter filter : filters) {
            DeliveryPartition partition = getDeliveryChannels(filter);
            webhook.putAll(partition.webhook());
            direct.putAll(partition.direct());
        }
        // A configuration reload between lookups must not send twice via different transports.
        direct.keySet().removeAll(webhook.keySet());
        return new DeliveryPartition(Map.copyOf(webhook), Map.copyOf(direct));
    }

}
