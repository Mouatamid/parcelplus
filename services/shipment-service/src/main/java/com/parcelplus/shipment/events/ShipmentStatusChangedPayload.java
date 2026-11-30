package com.parcelplus.shipment.events;

import com.parcelplus.shipment.domain.ShipmentStatus;

/** Payload of ShipmentStatusChanged v1. Mirrors contracts/events/shipment-status-changed.v1.schema.json. */
public record ShipmentStatusChangedPayload(
        ShipmentStatus status,
        String hubCode) implements EventPayload {
}
