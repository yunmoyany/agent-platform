package com.agent.platform.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Enables {@code @Scheduled} sweepers for the Agent Checkpoint state machine.
 * Kept in a dedicated configuration class so the main application class is not modified.
 */
@Configuration
@EnableScheduling
public class CheckpointScheduleConfig {
}
