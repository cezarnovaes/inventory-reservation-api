package com.cezar.inventory.reservation;

import java.time.Instant;
import java.util.UUID;

public record Reservation(UUID id, UUID productId, int quantity, ReservationStatus status, Instant expiresAt,
                          String idempotencyKey, String requestFingerprint, Instant createdAt, Instant updatedAt) {
}
