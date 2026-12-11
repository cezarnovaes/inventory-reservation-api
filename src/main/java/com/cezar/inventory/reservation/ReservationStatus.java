package com.cezar.inventory.reservation;

/**
 * Ciclo de vida de uma reserva:
 * <pre>
 *            confirm             (unidades saem do estoque)
 *   PENDING ─────────▶ CONFIRMED
 *      │  cancel
 *      ├─────────────▶ CANCELLED  (unidades voltam a ficar disponíveis)
 *      │  ttl venceu
 *      └─────────────▶ EXPIRED    (unidades voltam a ficar disponíveis)
 * </pre>
 * Só existe saída de PENDING, e cada reserva sai de PENDING uma única vez. É isso que garante que as
 * unidades de uma reserva são devolvidas ou consumidas exatamente uma vez.
 */
public enum ReservationStatus {
    PENDING, CONFIRMED, CANCELLED, EXPIRED
}
