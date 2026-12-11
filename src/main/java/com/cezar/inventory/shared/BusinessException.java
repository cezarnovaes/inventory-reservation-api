package com.cezar.inventory.shared;

/** Erro esperado de regra de negócio. Vira uma resposta RFC 9457 no {@link ApiExceptionHandler}. */
public class BusinessException extends RuntimeException {

    private final ErrorCode code;

    public BusinessException(ErrorCode code, String detail) {
        super(detail);
        this.code = code;
    }

    public ErrorCode code() {
        return code;
    }
}
