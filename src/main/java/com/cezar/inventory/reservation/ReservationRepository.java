package com.cezar.inventory.reservation;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ReservationRepository {

    private static final RowMapper<Reservation> MAPPER = ReservationRepository::map;
    private static final String COLUMNS =
            "id, product_id, quantity, status, expires_at, idempotency_key, request_fingerprint, created_at, updated_at";

    private final JdbcClient jdbc;

    public ReservationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Lança DuplicateKeyException se o idempotency_key já existe. */
    public Reservation insert(UUID productId, int quantity, Instant expiresAt, Instant now,
                              String idempotencyKey, String fingerprint) {
        return jdbc.sql("""
                        INSERT INTO reservation (product_id, quantity, expires_at, idempotency_key, request_fingerprint, created_at, updated_at)
                        VALUES (:productId, :quantity, :expiresAt, :key, :fingerprint, :now, :now)
                        RETURNING\s""" + COLUMNS)
                .param("productId", productId)
                .param("quantity", quantity)
                .param("expiresAt", Timestamp.from(expiresAt))
                .param("key", idempotencyKey)
                .param("fingerprint", fingerprint)
                .param("now", Timestamp.from(now))
                .query(MAPPER)
                .single();
    }

    public Optional<Reservation> findById(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM reservation WHERE id = :id")
                .param("id", id)
                .query(MAPPER)
                .optional();
    }

    public Optional<Reservation> findByIdempotencyKey(String key) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM reservation WHERE idempotency_key = :key")
                .param("key", key)
                .query(MAPPER)
                .optional();
    }

    /**
     * Tira a reserva de PENDING para {@code target}, se ela ainda estiver PENDING e a condição de tempo valer.
     * Devolve a reserva já atualizada, ou vazio se outra operação chegou antes (ou se o tempo não bate).
     * <p>
     * É o "compare-and-set" da reserva: confirmar, cancelar e expirar disputam a mesma linha, e o
     * {@code WHERE status = 'PENDING'} faz só uma delas ganhar. A perdedora espera o lock da linha, o
     * PostgreSQL reavalia o WHERE, vê que já não é PENDING e atualiza 0 linhas. Por isso as unidades
     * nunca são devolvidas duas vezes.
     *
     * @param timeRule {@link TimeRule#BEFORE_EXPIRY} para confirmar/cancelar (só se ainda não venceu),
     *                 {@link TimeRule#AFTER_EXPIRY} para expirar (só se já venceu)
     */
    public Optional<Reservation> leavePending(UUID id, ReservationStatus target, TimeRule timeRule, Instant now) {
        return jdbc.sql("""
                        UPDATE reservation
                           SET status = :target, updated_at = :now
                         WHERE id = :id AND status = 'PENDING' AND\s""" + timeRule.condition + "\nRETURNING " + COLUMNS)
                .param("id", id)
                .param("target", target.name())
                .param("now", Timestamp.from(now))
                .query(MAPPER)
                .optional();
    }

    /**
     * IDs de reservas PENDING já vencidas, as mais antigas primeiro. Sem lock: quem garante que cada uma
     * expira uma vez só é o {@link #leavePending}. Duas instâncias podem pegar o mesmo ID; uma ganha, a
     * outra atualiza 0 linhas.
     *
     * @param productId null para todos os produtos
     */
    public List<UUID> findExpiredPendingIds(UUID productId, Instant now, int limit) {
        return jdbc.sql("""
                        SELECT id FROM reservation
                         WHERE status = 'PENDING' AND expires_at <= :now
                           AND (CAST(:productId AS uuid) IS NULL OR product_id = :productId)
                         ORDER BY expires_at
                         LIMIT :limit
                        """)
                .param("now", Timestamp.from(now))
                .param("productId", productId)
                .param("limit", limit)
                .query(UUID.class)
                .list();
    }

    public enum TimeRule {
        BEFORE_EXPIRY("expires_at > :now"),
        AFTER_EXPIRY("expires_at <= :now");

        private final String condition;

        TimeRule(String condition) {
            this.condition = condition;
        }
    }

    private static Reservation map(ResultSet rs, int row) throws SQLException {
        return new Reservation(
                rs.getObject("id", UUID.class),
                rs.getObject("product_id", UUID.class),
                rs.getInt("quantity"),
                ReservationStatus.valueOf(rs.getString("status")),
                rs.getTimestamp("expires_at").toInstant(),
                rs.getString("idempotency_key"),
                rs.getString("request_fingerprint"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }
}
