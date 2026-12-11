package com.cezar.inventory.reservation;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.cezar.inventory.support.Api.Response;
import com.cezar.inventory.support.IntegrationTest;

/**
 * Se a linha de um produto fica presa (uma transação travada, um processo lento), quem chega depois não espera
 * para sempre: o lock_timeout de 5 s estoura e a API responde 503 STOCK_BUSY com Retry-After.
 * Este teste leva ~5 s de propósito.
 */
class LockTimeoutTest extends IntegrationTest {

    @Autowired
    DataSource dataSource;

    @Test
    void requestStuckBehindALockGives503InsteadOfHanging() throws Exception {
        UUID product = api.createProduct(5);

        try (Connection blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            try (PreparedStatement lock = blocker.prepareStatement("SELECT 1 FROM product WHERE id = ? FOR UPDATE")) {
                lock.setObject(1, product);
                lock.executeQuery();
            }

            long start = System.nanoTime();
            Response r = api.reserve(product, 1);
            long seconds = (System.nanoTime() - start) / 1_000_000_000;

            assertThat(r.status()).isEqualTo(503);
            assertThat(r.code()).isEqualTo("STOCK_BUSY");
            assertThat(r.raw().headers().firstValue("Retry-After")).hasValue("1");
            assertThat(seconds).isBetween(4L, 8L);
            blocker.rollback();
        }

        // Lock liberado: tudo volta ao normal, e a tentativa que falhou não deixou nada pela metade
        assertThat(api.product(product).path("reserved").asInt()).isZero();
        assertThat(api.reserve(product, 1).status()).isEqualTo(201);
    }
}
