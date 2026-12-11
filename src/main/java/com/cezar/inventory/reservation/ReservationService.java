package com.cezar.inventory.reservation;

import static com.cezar.inventory.reservation.ReservationRepository.TimeRule.AFTER_EXPIRY;
import static com.cezar.inventory.reservation.ReservationRepository.TimeRule.BEFORE_EXPIRY;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.cezar.inventory.product.Product;
import com.cezar.inventory.product.ProductRepository;
import com.cezar.inventory.product.ProductService;
import com.cezar.inventory.shared.BusinessException;
import com.cezar.inventory.shared.ErrorCode;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Regras de negócio das reservas.
 * <p>
 * As transações são abertas com {@link TransactionTemplate}, e não com {@code @Transactional}, de propósito:
 * aqui um mesmo método precisa de várias transações curtas em sequência (tentar reservar, expirar as vencidas,
 * tentar de novo). Com {@code @Transactional} isso exigiria separar em outra classe, porque chamar um método
 * anotado da própria classe ignora a anotação (o proxy não é usado). Com o template a fronteira fica visível
 * no código.
 */
@Service
public class ReservationService {

    private static final Logger log = LoggerFactory.getLogger(ReservationService.class);

    private final ProductRepository products;
    private final ReservationRepository reservations;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final ReservationProperties props;
    private final MeterRegistry metrics;

    public ReservationService(ProductRepository products, ReservationRepository reservations, TransactionTemplate tx,
                              Clock clock, ReservationProperties props, MeterRegistry metrics) {
        this.products = products;
        this.reservations = reservations;
        this.tx = tx;
        this.clock = clock;
        this.props = props;
        this.metrics = metrics;
    }

    /** @param replayed true quando a resposta é a de um pedido anterior com o mesmo Idempotency-Key */
    public record ReserveResult(Reservation reservation, boolean replayed) {
    }

    public ReserveResult reserve(UUID productId, int quantity, String idempotencyKey) {
        if (quantity > props.maxQuantity()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Máximo de " + props.maxQuantity() + " unidades por reserva");
        }
        String fingerprint = productId + ":" + quantity;

        // 1. Mesmo pedido repetido (retry do cliente, timeout de rede): devolve a reserva que já existe
        if (idempotencyKey != null) {
            Optional<Reservation> previous = reservations.findByIdempotencyKey(idempotencyKey);
            if (previous.isPresent()) {
                return replay(previous.get(), fingerprint);
            }
        }

        // 2. Tenta reservar
        Optional<ReserveResult> result = attempt(productId, quantity, idempotencyKey, fingerprint);

        // 3. Faltou estoque? Talvez haja reservas vencidas que o expirador ainda não varreu (ele roda a cada
        //    poucos segundos). Libera as desse produto agora e tenta mais uma vez: uma reserva morta nunca
        //    impede uma venda.
        if (result.isEmpty() && expireOverdue(productId, props.sweeper().batchSize()) > 0) {
            result = attempt(productId, quantity, idempotencyKey, fingerprint);
        }

        return result.orElseGet(() -> rejected(productId, quantity, idempotencyKey, fingerprint));
    }

    private Optional<ReserveResult> attempt(UUID productId, int quantity, String key, String fingerprint) {
        try {
            return tx.execute(status -> {
                if (!products.tryReserve(productId, quantity)) {
                    return Optional.empty();
                }
                Instant now = clock.instant();
                Reservation created = reservations.insert(productId, quantity, now.plus(props.ttl()), now, key, fingerprint);
                metrics.counter("inventory.reservations", "outcome", "created").increment();
                log.info("Reserva {} criada: produto={} quantidade={} expira={}", created.id(), productId, quantity, created.expiresAt());
                return Optional.of(new ReserveResult(created, false));
            });
        } catch (DuplicateKeyException e) {
            // Duas requisições com a mesma chave chegaram juntas e as duas passaram pelo passo 1.
            // A UNIQUE do banco barrou a segunda; o rollback desfez também o "reserved + q" dela.
            return Optional.of(replay(reservations.findByIdempotencyKey(key).orElseThrow(), fingerprint));
        }
    }

    private ReserveResult rejected(UUID productId, int quantity, String key, String fingerprint) {
        // Corrida rara: outra requisição com a mesma chave reservou as últimas unidades enquanto esta tentava
        if (key != null) {
            Optional<Reservation> previous = reservations.findByIdempotencyKey(key);
            if (previous.isPresent()) {
                return replay(previous.get(), fingerprint);
            }
        }
        Product product = products.findById(productId).orElseThrow(() -> ProductService.notFound(productId));
        metrics.counter("inventory.reservations", "outcome", "rejected").increment();
        throw new BusinessException(ErrorCode.INSUFFICIENT_STOCK,
                "Disponível: " + product.available() + ", pedido: " + quantity);
    }

    private ReserveResult replay(Reservation previous, String fingerprint) {
        if (!fingerprint.equals(previous.requestFingerprint())) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_KEY_REUSED,
                    "Essa Idempotency-Key já foi usada para outro produto ou quantidade");
        }
        metrics.counter("inventory.reservations", "outcome", "replayed").increment();
        return new ReserveResult(get(previous.id()), true);
    }

    /** Consulta o status. Se a reserva venceu e o expirador ainda não passou, expira agora: o status lido é sempre verdadeiro. */
    public Reservation get(UUID id) {
        Reservation r = reservations.findById(id).orElseThrow(() -> notFound(id));
        Instant now = clock.instant();
        if (r.status() == ReservationStatus.PENDING && !r.expiresAt().isAfter(now)) {
            expire(id, now);
            r = reservations.findById(id).orElseThrow();
        }
        return r;
    }

    /** Confirma a compra: as unidades saem de "reservado" e saem do estoque. Confirmar duas vezes é inofensivo. */
    public Reservation confirm(UUID id) {
        Instant now = clock.instant();
        Optional<Reservation> confirmed = tx.execute(status -> reservations.leavePending(id, ReservationStatus.CONFIRMED, BEFORE_EXPIRY, now)
                .map(r -> {
                    products.consume(r.productId(), r.quantity());
                    return r;
                }));
        if (confirmed.isPresent()) {
            metrics.counter("inventory.reservations", "outcome", "confirmed").increment();
            log.info("Reserva {} confirmada", id);
            return confirmed.get();
        }
        // Não estava PENDING (ou já venceu). Descobre o porquê para responder direito.
        Reservation current = get(id);
        return switch (current.status()) {
            case CONFIRMED -> current;
            case EXPIRED -> throw expired(id);
            case CANCELLED -> throw notPending(id, "foi cancelada");
            case PENDING -> throw new IllegalStateException("Reserva " + id + " pendente e não confirmada");
        };
    }

    /** Cancela: as unidades voltam a ficar disponíveis. Cancelar duas vezes é inofensivo. */
    public Reservation cancel(UUID id) {
        Instant now = clock.instant();
        Optional<Reservation> cancelled = tx.execute(status -> reservations.leavePending(id, ReservationStatus.CANCELLED, BEFORE_EXPIRY, now)
                .map(r -> {
                    products.release(r.productId(), r.quantity());
                    return r;
                }));
        if (cancelled.isPresent()) {
            metrics.counter("inventory.reservations", "outcome", "cancelled").increment();
            log.info("Reserva {} cancelada", id);
            return cancelled.get();
        }
        Reservation current = get(id);
        return switch (current.status()) {
            case CANCELLED -> current;
            case EXPIRED -> throw expired(id);
            case CONFIRMED -> throw notPending(id, "já foi confirmada");
            case PENDING -> throw new IllegalStateException("Reserva " + id + " pendente e não cancelada");
        };
    }

    /**
     * Expira as reservas vencidas (de um produto, ou de todos com {@code productId == null}).
     * Cada uma em sua própria transação curta: um lote grande numa transação só seguraria os locks de
     * vários produtos ao mesmo tempo e travaria as vendas desses produtos enquanto durasse.
     *
     * @return quantas reservas este chamado expirou
     */
    public int expireOverdue(UUID productId, int limit) {
        Instant now = clock.instant();
        List<UUID> ids = reservations.findExpiredPendingIds(productId, now, limit);
        int expired = 0;
        for (UUID id : ids) {
            if (expire(id, now)) {
                expired++;
            }
        }
        return expired;
    }

    private boolean expire(UUID id, Instant now) {
        Boolean done = tx.execute(status -> reservations.leavePending(id, ReservationStatus.EXPIRED, AFTER_EXPIRY, now)
                .map(r -> {
                    products.release(r.productId(), r.quantity());
                    return true;
                })
                .orElse(false));
        if (Boolean.TRUE.equals(done)) {
            metrics.counter("inventory.reservations", "outcome", "expired").increment();
            log.info("Reserva {} expirada", id);
            return true;
        }
        return false;
    }

    private static BusinessException notFound(UUID id) {
        return new BusinessException(ErrorCode.RESERVATION_NOT_FOUND, "Reserva " + id + " não existe");
    }

    private static BusinessException expired(UUID id) {
        return new BusinessException(ErrorCode.RESERVATION_EXPIRED, "Reserva " + id + " expirou e as unidades foram devolvidas");
    }

    private static BusinessException notPending(UUID id, String why) {
        return new BusinessException(ErrorCode.RESERVATION_NOT_PENDING, "Reserva " + id + " " + why);
    }
}
