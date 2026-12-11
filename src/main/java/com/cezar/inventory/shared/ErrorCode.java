package com.cezar.inventory.shared;

import org.springframework.http.HttpStatus;

/**
 * Todos os erros de negócio da API. O cliente decide pelo {@code code} (estável), não pelo texto
 * (que pode mudar) nem só pelo status HTTP (vários erros diferentes são 409).
 */
public enum ErrorCode {
    VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "Dados inválidos"),
    MALFORMED_REQUEST(HttpStatus.BAD_REQUEST, "Requisição malformada"),
    PRODUCT_NOT_FOUND(HttpStatus.NOT_FOUND, "Produto não encontrado"),
    RESERVATION_NOT_FOUND(HttpStatus.NOT_FOUND, "Reserva não encontrada"),
    DUPLICATE_SKU(HttpStatus.CONFLICT, "SKU já cadastrado"),
    INSUFFICIENT_STOCK(HttpStatus.CONFLICT, "Estoque insuficiente"),
    RESERVATION_EXPIRED(HttpStatus.CONFLICT, "Reserva expirada"),
    RESERVATION_NOT_PENDING(HttpStatus.CONFLICT, "Reserva não está mais pendente"),
    IDEMPOTENCY_KEY_REUSED(HttpStatus.UNPROCESSABLE_CONTENT, "Idempotency-Key já usada com outro conteúdo"),
    STOCK_BUSY(HttpStatus.SERVICE_UNAVAILABLE, "Estoque ocupado, tente novamente"),
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "Erro interno");

    private final HttpStatus status;
    private final String title;

    ErrorCode(HttpStatus status, String title) {
        this.status = status;
        this.title = title;
    }

    public HttpStatus status() {
        return status;
    }

    public String title() {
        return title;
    }
}
