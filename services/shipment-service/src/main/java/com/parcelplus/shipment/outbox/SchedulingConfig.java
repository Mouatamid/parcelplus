package com.parcelplus.shipment.outbox;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Switches on @Scheduled processing. Harmless when the publisher itself is disabled. */
@Configuration
@EnableScheduling
public class SchedulingConfig {
}
