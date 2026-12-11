package com.cezar.inventory.reservation;

import java.net.URI;
import java.time.Instant;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;

@RestController
@RequestMapping("/reservations")
@Tag(name = "Reservas", description = "Reservar, confirmar, cancelar e consultar")
public class ReservationController {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    static final String REPLAYED = "Idempotent-Replayed";

    private final ReservationService service;

    public ReservationController(ReservationService service) {
        this.service = service;
    }

    @PostMapping
    @Operation(summary = "Reservar unidades de um produto",
            description = "201 quando cria; 200 com o header Idempotent-Replayed quando a mesma Idempotency-Key já criou a reserva antes; 409 INSUFFICIENT_STOCK quando não há unidades")
    public ResponseEntity<ReservationResponse> reserve(
            @Parameter(description = "Opcional. Repetir o pedido com a mesma chave devolve a mesma reserva em vez de criar outra")
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false)
            @Size(min = 1, max = 100) @Pattern(regexp = "[\\x21-\\x7E]+", message = "use só caracteres ASCII visíveis") String idempotencyKey,
            @Valid @RequestBody ReserveRequest request) {
        var result = service.reserve(request.productId(), request.quantity(), idempotencyKey);
        var body = ReservationResponse.of(result.reservation());
        if (result.replayed()) {
            return ResponseEntity.ok().header(REPLAYED, "true").body(body);
        }
        return ResponseEntity.created(URI.create("/reservations/" + body.id())).body(body);
    }

    @GetMapping("/{id}")
    @Operation(summary = "Consultar status da reserva")
    public ReservationResponse get(@PathVariable UUID id) {
        return ReservationResponse.of(service.get(id));
    }

    @PostMapping("/{id}/confirm")
    @Operation(summary = "Confirmar a compra (as unidades saem do estoque)")
    public ReservationResponse confirm(@PathVariable UUID id) {
        return ReservationResponse.of(service.confirm(id));
    }

    @PostMapping("/{id}/cancel")
    @Operation(summary = "Cancelar a reserva (as unidades voltam a ficar disponíveis)")
    public ReservationResponse cancel(@PathVariable UUID id) {
        return ReservationResponse.of(service.cancel(id));
    }

    public record ReserveRequest(@NotNull UUID productId, @NotNull @Positive Integer quantity) {
    }

    public record ReservationResponse(UUID id, UUID productId, int quantity, ReservationStatus status,
                                      Instant expiresAt, Instant createdAt, Instant updatedAt) {
        static ReservationResponse of(Reservation r) {
            return new ReservationResponse(r.id(), r.productId(), r.quantity(), r.status(), r.expiresAt(), r.createdAt(), r.updatedAt());
        }
    }
}
