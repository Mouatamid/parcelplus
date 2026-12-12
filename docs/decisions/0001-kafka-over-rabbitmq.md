# 0001. Kafka over RabbitMQ
Date: 2026-11-19. Amended: 2026-12-12 (retention). Status: accepted

## Context
shipment-service publishes scan events. tracking-service builds a read model from them.
- Events for one shipment must be applied in order: `ShipmentCreated` (sequence 0) before any `ShipmentStatusChanged`.
- Delivery is at-least-once, so the consumer is idempotent and uses `sequence` to detect duplicates and gaps.
- The read model (`tracking_db`) must be rebuildable from history, for example after a consumer bug.
- More consumers may be added later (the stretch notification-service) without changing the producer.
- One developer, local runs through Docker Compose, a fixed deadline.

## Decision
Use Apache Kafka (KRaft mode, no ZooKeeper), one broker.
One topic `shipment.events.v1`, key = `shipmentId`, 3 partitions, replication factor 1, plus a dead-letter topic `shipment.events.v1.dlt`.

Retention: `shipment.events.v1` is created with `retention.ms=-1`, so Kafka never deletes its records and the topic
is the complete event history. This is what makes replay real: with the default of 7 days, a rebuild would
silently produce a read model that only knows the last week. Compaction is not an option, because events are
not state: the timeline needs every status change, not only the latest per key.
The dead-letter topic keeps the broker default retention (7 days). Dead-lettered events are meant to be
looked at and fixed, not kept as history, and they are not part of a replay.
The setting lives in the topic creation (`infra/compose`, `kafka-init`) and must be repeated wherever the topic
is created for AWS, or the replay promise silently stops holding there.

### Replay procedure
Use it to rebuild `tracking_db` after a consumer bug or a schema change in the read model.
1. Stop tracking-service (the consumer). Offsets of an active consumer group cannot be reset, and a running
   consumer would apply events on top of a half-emptied read model.
2. Truncate the read model: `tracking_timeline` and `tracking_view` in `tracking_db`.
3. Reset the group's offsets to the earliest record:
   `kafka-consumer-groups.sh --bootstrap-server <broker> --group <tracking-service group id> --topic shipment.events.v1 --reset-offsets --to-earliest --execute`
4. Start tracking-service. It reads the topic from the beginning and rebuilds the model by applying the
   sequence rules (`sequence <= last_sequence` is a duplicate and is ignored, `last_sequence + 1` is applied).
5. Check the result: the row count of `tracking_view` equals the number of `ShipmentCreated` events, and each
   `last_sequence` matches the shipment's status history in `shipment_db`.

Events in the dead-letter topic are not replayed by this procedure.

## Alternatives considered
- **RabbitMQ (classic queues).** Simpler to run and a good fit for task distribution. It lost because
  a message is removed once acknowledged, so there is no replay, and ordering is only kept with a single
  consumer per queue. Rebuilding the read model and adding a second independent consumer would both need extra work.
- **RabbitMQ Streams.** Gives a log with replay, so it narrows the gap. It lost because it is a newer,
  less common part of RabbitMQ and I would be using the product against its main model.
- **AWS SQS FIFO.** Ordering per message group, managed, cheap. It lost because it has no replay,
  it does not run locally without an emulator, and it ties the design to AWS.
- **No broker (modular monolith).** The honest production answer for a system this size, see `architecture.md` section 2.
  It lost because the project exists to demonstrate event-driven design.

## Consequences
Easier:
- Per-shipment ordering: same key, same partition.
- Replay: reset the consumer offset and rebuild `tracking_db` (procedure above). Because nothing is ever
  deleted, this works however old the data is.
- A new consumer group reads the same topic without touching the producer.

Harder, and accepted:
- More concepts to learn and defend: partitions, offsets, consumer groups, rebalancing.
- Ordering exists only inside one shipment, not across shipments.
- 3 partitions means at most 3 active consumers per group.
- Replication factor 1 on a single broker: losing the broker loses the log. Acceptable for a demo, not for production (see 0002).
- At-least-once delivery forces the idempotent consumer and the sequence rules.
- Disk growth: with `retention.ms=-1` the log only grows. An event is roughly 300 bytes of JSON before
  Kafka's own overhead (my estimate from the current payloads, not a measurement), so a million events is
  in the order of a third of a gigabyte. That is nothing for demo traffic, but the volume is not bounded by
  design: on the single EBS volume of ADR 0002 a full disk stops the broker, and with it every shipment event.
  Accepted because the data volume is tiny and the simulator will be rate limited. Needed: a disk-usage alarm
  on the broker instance, and a revisit of this decision (time-based retention, or tiered storage) if the
  volume ever grows beyond a demo.
- Replay is a manual, offline procedure: the read model is empty and stale until the consumer has caught up.
