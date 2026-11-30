package com.parcelplus.shipment.events;

/** The "payload" part of an event. Sealed: the compiler knows every event type this service can publish. */
public sealed interface EventPayload permits ShipmentCreatedPayload, ShipmentStatusChangedPayload {
}
