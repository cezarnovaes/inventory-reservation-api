package com.cezar.inventory.reservation;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Configuração em application.yml, prefixo {@code inventory.reservation}. */
@ConfigurationProperties("inventory.reservation")
public record ReservationProperties(Duration ttl, int maxQuantity, Sweeper sweeper) {

    public record Sweeper(boolean enabled, Duration interval, int batchSize) {
    }
}
