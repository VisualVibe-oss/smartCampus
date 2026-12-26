package com.example.demo.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Active la planification Spring pour le nettoyage périodique des sessions expirées (SC-190).
 * Désactivable explicitement par {@code smartcampus.security.cleanup.enabled=false} (ex. tests).
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(
        prefix = "smartcampus.security.cleanup",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class SchedulingConfig {
}
