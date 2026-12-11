package com.cezar.inventory.reservation;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.cezar.inventory.support.Api.Response;
import com.cezar.inventory.support.IntegrationTest;

import tools.jackson.databind.JsonNode;

/**
 * Concorrência de verdade: várias threads, requisições HTTP reais, PostgreSQL real.
 * Um "portão" (CountDownLatch) segura todas as threads até estarem prontas e solta todas juntas,
 * para que as requisições cheguem ao mesmo tempo e não uma depois da outra.
 */
class ConcurrencyTest extends IntegrationTest {

    @Autowired
    ReservationService service;

    /** O cenário de validação do desafio. Repetido 20 vezes porque um bug de corrida pode passar uma vez por sorte. */
    @RepeatedTest(20)
    void tenClientsFiveUnitsOnlyFiveReservationsSucceed() throws Exception {
        UUID product = api.createProduct(5);

        List<Response> responses = runTogether(10, i -> api.reserve(product, 1));

        assertThat(responses).filteredOn(r -> r.status() == 201).hasSize(5);
        assertThat(responses).filteredOn(r -> r.status() == 409)
                .hasSize(5)
                .allSatisfy(r -> assertThat(r.code()).isEqualTo("INSUFFICIENT_STOCK"));

        JsonNode p = api.product(product);
        assertThat(p.path("onHand").asInt()).isEqualTo(5);
        assertThat(p.path("reserved").asInt()).isEqualTo(5);
        assertThat(p.path("available").asInt()).isZero();
        assertThat(countReservations(product, "PENDING")).isEqualTo(5);
    }

    /**
     * Caos controlado: 60 clientes reservam quantidades aleatórias, depois confirmam ou cancelam ao mesmo tempo.
     * No fim, os contadores do produto têm de bater exatamente com as reservas gravadas.
     */
    @Test
    void countersAlwaysMatchTheReservationsUnderMixedLoad() throws Exception {
        UUID product = api.createProduct(50);

        List<Response> reserved = runTogether(60, i -> api.reserve(product, ThreadLocalRandom.current().nextInt(1, 4)));
        List<UUID> created = reserved.stream().filter(r -> r.status() == 201).map(Response::id).toList();
        assertThat(created).isNotEmpty();

        runTogether(created.size(), i -> i % 2 == 0
                ? api.post("/reservations/" + created.get(i) + "/confirm", null)
                : api.post("/reservations/" + created.get(i) + "/cancel", null));

        int confirmed = sumQuantity(product, "CONFIRMED");
        int pending = sumQuantity(product, "PENDING");
        JsonNode p = api.product(product);
        assertThat(p.path("onHand").asInt()).isEqualTo(50 - confirmed);
        assertThat(p.path("reserved").asInt()).isEqualTo(pending).isZero();
        assertThat(p.path("available").asInt()).isGreaterThanOrEqualTo(0);
    }

    /** Confirmar e cancelar a mesma reserva ao mesmo tempo: exatamente uma das duas vence. */
    @RepeatedTest(10)
    void confirmAndCancelRaceHasExactlyOneWinner() throws Exception {
        UUID product = api.createProduct(3);
        UUID reservation = api.reserve(product, 2).id();

        List<Response> results = runTogether(2, i -> i == 0
                ? api.post("/reservations/" + reservation + "/confirm", null)
                : api.post("/reservations/" + reservation + "/cancel", null));

        assertThat(results).filteredOn(r -> r.status() == 200).hasSize(1);
        assertThat(results).filteredOn(r -> r.status() == 409)
                .singleElement()
                .satisfies(r -> assertThat(r.code()).isEqualTo("RESERVATION_NOT_PENDING"));

        String finalStatus = api.get("/reservations/" + reservation).body().path("status").asString();
        JsonNode p = api.product(product);
        assertThat(p.path("reserved").asInt()).isZero();
        assertThat(p.path("onHand").asInt()).isEqualTo(finalStatus.equals("CONFIRMED") ? 1 : 3);
    }

    /**
     * Três expiradores (como três instâncias da aplicação) varrendo as mesmas reservas ao mesmo tempo.
     * Se alguma reserva devolvesse as unidades duas vezes, reserved ficaria negativo e a CHECK do banco explodiria;
     * aqui verificamos que ele volta exatamente a zero.
     */
    @Test
    void parallelSweepersReleaseEachReservationOnce() throws Exception {
        UUID product = api.createProduct(30);
        for (int i = 0; i < 30; i++) {
            assertThat(api.reserve(product, 1).status()).isEqualTo(201);
        }
        clock.advance(java.time.Duration.ofMinutes(11));

        List<Integer> expiredPerSweeper = runTogether(3, i -> service.expireOverdue(product, 1000));

        assertThat(expiredPerSweeper.stream().mapToInt(Integer::intValue).sum()).isEqualTo(30);
        assertThat(api.product(product).path("reserved").asInt()).isZero();
        assertThat(countReservations(product, "EXPIRED")).isEqualTo(30);
    }

    /** Dez retries simultâneos do mesmo pedido (mesma Idempotency-Key): uma reserva só, e todos recebem a mesma. */
    @RepeatedTest(5)
    void sameIdempotencyKeyConcurrentlyCreatesOneReservation() throws Exception {
        UUID product = api.createProduct(100);
        String key = "order-" + UUID.randomUUID();

        List<Response> responses = runTogether(10, i -> api.reserve(product, 2, key));

        assertThat(responses).allSatisfy(r -> assertThat(r.status()).isIn(200, 201));
        assertThat(responses).filteredOn(r -> r.status() == 201).hasSize(1);
        assertThat(responses.stream().map(Response::id).distinct()).hasSize(1);
        assertThat(api.product(product).path("reserved").asInt()).isEqualTo(2);
        assertThat(countReservations(product, "PENDING")).isEqualTo(1);
    }

    // ---------------------------------------------------------------------------------------------

    interface Task<T> {
        T run(int index) throws Exception;
    }

    private static <T> List<T> runTogether(int threads, Task<T> task) throws Exception {
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int index = i;
                Callable<T> c = () -> {
                    ready.countDown();
                    go.await();
                    return task.run(index);
                };
                futures.add(pool.submit(c));
            }
            ready.await();
            go.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> f : futures) {
                results.add(f.get());
            }
            return results;
        }
    }

    private int countReservations(UUID product, String status) {
        return jdbc.sql("SELECT count(*) FROM reservation WHERE product_id = :p AND status = :s")
                .params(Map.of("p", product, "s", status)).query(Integer.class).single();
    }

    private int sumQuantity(UUID product, String status) {
        return jdbc.sql("SELECT coalesce(sum(quantity), 0) FROM reservation WHERE product_id = :p AND status = :s")
                .params(Map.of("p", product, "s", status)).query(Integer.class).single();
    }
}
