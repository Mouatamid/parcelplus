package com.parcelplus.shipment.events;

import com.parcelplus.shipment.domain.ServiceLevel;

/** Payload of ShipmentCreated v1. Mirrors contracts/events/shipment-created.v1.schema.json. */
public record ShipmentCreatedPayload(
        String trackingCode,
        String originHub,
        String destinationHub,
        ServiceLevel serviceLevel) implements EventPayload {
}
