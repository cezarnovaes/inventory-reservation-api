package com.cezar.inventory.product;

import java.time.Instant;
import java.util.UUID;

/**
 * @param onHand   unidades físicas ainda não vendidas
 * @param reserved unidades presas em reservas PENDING
 */
public record Product(UUID id, String sku, String name, int onHand, int reserved, Instant createdAt, Instant updatedAt) {

    /** O que ainda pode ser reservado agora. */
    public int available() {
        return onHand - reserved;
    }
}
