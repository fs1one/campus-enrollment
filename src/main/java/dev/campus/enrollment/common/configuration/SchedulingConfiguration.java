package dev.campus.enrollment.common.configuration;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Scheduling lives in its own configuration so scheduled jobs keep running even when the
 * queue dispatcher is switched off (for example while filling the queue in a failover test,
 * or when only the reservation sweeper is wanted).
 */
@Configuration
@EnableScheduling
public class SchedulingConfiguration {
}
