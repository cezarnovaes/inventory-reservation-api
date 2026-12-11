package com.cezar.inventory.shared;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.validation.method.ParameterErrors;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Um só formato de erro para a API inteira: Problem Details (RFC 9457) com uma propriedade extra
 * {@code code}. Exemplo:
 * <pre>
 * { "type": "about:blank", "title": "Estoque insuficiente", "status": 409,
 *   "detail": "Disponível: 0, pedido: 1", "code": "INSUFFICIENT_STOCK" }
 * </pre>
 * Herdar de {@link ResponseEntityExceptionHandler} faz os erros do próprio Spring (JSON quebrado,
 * método errado, tipo errado no path) saírem no mesmo formato.
 */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(BusinessException.class)
    ResponseEntity<ProblemDetail> business(BusinessException e) {
        return ResponseEntity.status(e.code().status()).body(problem(e.code(), e.getMessage()));
    }

    /**
     * O lock_timeout (5 s) ou o statement_timeout (10 s) estourou, por exemplo esperando a linha de um produto muito
     * disputado. Não é erro do cliente nem bug: é sobrecarga momentânea, então 503 + Retry-After diz "tente de novo
     * daqui a pouco". Qualquer outro erro de banco continua sendo 500.
     * <p>
     * O Spring não traduz o SQLState 55P03 (lock_not_available) do PostgreSQL para uma exceção própria: ele chega como
     * UncategorizedSQLException. Por isso a decisão é pelo SQLState, que é o contrato estável do banco.
     */
    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<ProblemDetail> database(DataAccessException e) {
        if (!(e instanceof PessimisticLockingFailureException || e instanceof QueryTimeoutException || isTimeout(e))) {
            return unexpected(e);
        }
        log.warn("Timeout esperando o banco: {}", e.getMostSpecificCause().getMessage());
        return ResponseEntity.status(ErrorCode.STOCK_BUSY.status())
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(problem(ErrorCode.STOCK_BUSY, "Muitas operações simultâneas no mesmo produto"));
    }

    /** Qualquer erro não previsto: 500 no mesmo formato, com o detalhe só no log (nunca stack trace para o cliente). */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> unexpected(Exception e) {
        log.error("Erro inesperado", e);
        return ResponseEntity.internalServerError().body(problem(ErrorCode.INTERNAL_ERROR, "Erro interno. Tente novamente."));
    }

    /** Body inválido (@Valid): devolve todos os campos com problema de uma vez, não só o primeiro. */
    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<Map<String, String>> errors = ex.getBindingResult().getFieldErrors().stream()
                .map(f -> Map.of("field", f.getField(), "message", String.valueOf(f.getDefaultMessage())))
                .toList();
        ProblemDetail body = problem(ErrorCode.VALIDATION_FAILED, "Um ou mais campos são inválidos");
        body.setProperty("errors", errors);
        return ResponseEntity.badRequest().body(body);
    }

    /**
     * Validação feita pelo próprio método do controller (@Max no query param, @Size no Idempotency-Key).
     * Quando um método tem restrições assim, o Spring valida o @Valid do body por esse mesmo caminho, então
     * os erros de campo do body também chegam aqui (como ParameterErrors).
     */
    @Override
    protected ResponseEntity<Object> handleHandlerMethodValidationException(HandlerMethodValidationException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        List<Map<String, String>> errors = ex.getParameterValidationResults().stream()
                .flatMap(r -> r instanceof ParameterErrors body
                        ? body.getFieldErrors().stream().map(f -> Map.of(
                                "field", f.getField(), "message", String.valueOf(f.getDefaultMessage())))
                        : r.getResolvableErrors().stream().map(err -> Map.of(
                                "field", String.valueOf(r.getMethodParameter().getParameterName()),
                                "message", String.valueOf(err.getDefaultMessage()))))
                .toList();
        ProblemDetail body = problem(ErrorCode.VALIDATION_FAILED, "Um ou mais parâmetros são inválidos");
        body.setProperty("errors", errors);
        return ResponseEntity.badRequest().body(body);
    }

    /** Erros do framework (JSON malformado, UUID inválido no path, header faltando...) ganham um code também. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
            HttpStatusCode statusCode, WebRequest request) {
        if (body instanceof ProblemDetail pd && pd.getProperties() == null) {
            pd.setProperty("code", statusCode.value() == 400 ? ErrorCode.MALFORMED_REQUEST.name() : "HTTP_" + statusCode.value());
        }
        return super.handleExceptionInternal(ex, body, headers, statusCode, request);
    }

    private static boolean isTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && ("55P03".equals(sql.getSQLState()) || "57014".equals(sql.getSQLState()))) {
                return true;
            }
        }
        return false;
    }

    private static ProblemDetail problem(ErrorCode code, String detail) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(code.status(), detail);
        pd.setTitle(code.title());
        pd.setProperty("code", code.name());
        return pd;
    }
}
