package com.cezar.inventory.reservation;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.cezar.inventory.support.Api.Response;
import com.cezar.inventory.support.IntegrationTest;

import tools.jackson.databind.JsonNode;

class ReservationApiTest extends IntegrationTest {

    @Autowired
    ReservationService service;

    @Autowired
    ReservationProperties props;

    @Nested
    class Reserve {

        @Test
        void createsPendingReservationAndHoldsUnits() {
            UUID product = api.createProduct(10);

            Response r = api.reserve(product, 3);

            assertThat(r.status()).isEqualTo(201);
            assertThat(r.raw().headers().firstValue("Location")).hasValue("/reservations/" + r.id());
            assertThat(r.body().path("status").asString()).isEqualTo("PENDING");
            assertThat(r.body().path("quantity").asInt()).isEqualTo(3);
            assertThat(Instant.parse(r.body().path("expiresAt").asString())).isEqualTo(clock.instant().plus(props.ttl()));
            JsonNode p = api.product(product);
            assertThat(p.path("reserved").asInt()).isEqualTo(3);
            assertThat(p.path("available").asInt()).isEqualTo(7);
            assertThat(p.path("onHand").asInt()).isEqualTo(10);
        }

        @Test
        void canTakeExactlyAllRemainingUnits() {
            UUID product = api.createProduct(4);
            assertThat(api.reserve(product, 4).status()).isEqualTo(201);
            assertThat(api.product(product).path("available").asInt()).isZero();
        }

        @Test
        void rejectsWhenNotEnoughStockAndChangesNothing() {
            UUID product = api.createProduct(2);

            Response r = api.reserve(product, 3);

            assertThat(r.status()).isEqualTo(409);
            assertThat(r.code()).isEqualTo("INSUFFICIENT_STOCK");
            assertThat(r.body().path("detail").asString()).isEqualTo("Disponível: 2, pedido: 3");
            assertThat(r.raw().headers().firstValue("Content-Type")).hasValue("application/problem+json");
            assertThat(api.product(product).path("reserved").asInt()).isZero();
        }

        @Test
        void unknownProductIs404() {
            Response r = api.reserve(UUID.randomUUID(), 1);
            assertThat(r.status()).isEqualTo(404);
            assertThat(r.code()).isEqualTo("PRODUCT_NOT_FOUND");
        }

        @Test
        void invalidBodyListsEveryBadField() {
            Response r = api.post("/reservations", Map.of("quantity", 0));
            assertThat(r.status()).isEqualTo(400);
            assertThat(r.code()).isEqualTo("VALIDATION_FAILED");
            assertThat(r.body().path("errors").valueStream().map(e -> e.path("field").asString()))
                    .containsExactlyInAnyOrder("productId", "quantity");
        }

        @Test
        void aboveMaximumPerReservationIs400() {
            UUID product = api.createProduct(1000);
            Response r = api.reserve(product, props.maxQuantity() + 1);
            assertThat(r.status()).isEqualTo(400);
            assertThat(r.code()).isEqualTo("VALIDATION_FAILED");
        }

        @Test
        void malformedJsonIs400WithCode() {
            Response r = api.post("/reservations", "{not json");
            assertThat(r.status()).isEqualTo(400);
            assertThat(r.code()).isEqualTo("MALFORMED_REQUEST");
        }

        @Test
        void unitsHeldByOverdueReservationsAreFreedOnTheSpot() {
            // O expirador está desligado nos testes: só a liberação na hora pode salvar esta venda
            UUID product = api.createProduct(1);
            UUID old = api.reserve(product, 1).id();
            clock.advance(props.ttl().plusSeconds(1));

            Response r = api.reserve(product, 1);

            assertThat(r.status()).isEqualTo(201);
            assertThat(status(old)).isEqualTo("EXPIRED");
            assertThat(api.product(product).path("reserved").asInt()).isEqualTo(1);
        }
    }

    @Nested
    class Idempotency {

        @Test
        void sameKeyReturnsSameReservationWithoutHoldingMoreUnits() {
            UUID product = api.createProduct(10);
            String key = "checkout-" + UUID.randomUUID();

            Response first = api.reserve(product, 2, key);
            Response retry = api.reserve(product, 2, key);

            assertThat(first.status()).isEqualTo(201);
            assertThat(retry.status()).isEqualTo(200);
            assertThat(retry.raw().headers().firstValue("Idempotent-Replayed")).hasValue("true");
            assertThat(retry.id()).isEqualTo(first.id());
            assertThat(api.product(product).path("reserved").asInt()).isEqualTo(2);
        }

        @Test
        void replayShowsCurrentStatus() {
            UUID product = api.createProduct(10);
            String key = "checkout-" + UUID.randomUUID();
            UUID id = api.reserve(product, 1, key).id();
            api.post("/reservations/" + id + "/confirm", null);

            Response retry = api.reserve(product, 1, key);

            assertThat(retry.status()).isEqualTo(200);
            assertThat(retry.body().path("status").asString()).isEqualTo("CONFIRMED");
        }

        @Test
        void sameKeyWithDifferentRequestIs422() {
            UUID product = api.createProduct(10);
            String key = "checkout-" + UUID.randomUUID();
            api.reserve(product, 2, key);

            Response other = api.reserve(product, 5, key);

            assertThat(other.status()).isEqualTo(422);
            assertThat(other.code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
            assertThat(api.product(product).path("reserved").asInt()).isEqualTo(2);
        }

        @Test
        void keyTooLongIs400() {
            UUID product = api.createProduct(10);
            Response r = api.reserve(product, 1, "k".repeat(101));
            assertThat(r.status()).isEqualTo(400);
            assertThat(r.code()).isEqualTo("VALIDATION_FAILED");
        }
    }

    @Nested
    class Confirm {

        @Test
        void removesUnitsFromStock() {
            UUID product = api.createProduct(10);
            UUID id = api.reserve(product, 3).id();

            Response r = api.post("/reservations/" + id + "/confirm", null);

            assertThat(r.status()).isEqualTo(200);
            assertThat(r.body().path("status").asString()).isEqualTo("CONFIRMED");
            JsonNode p = api.product(product);
            assertThat(p.path("onHand").asInt()).isEqualTo(7);
            assertThat(p.path("reserved").asInt()).isZero();
            assertThat(p.path("available").asInt()).isEqualTo(7);
        }

        @Test
        void confirmingTwiceIsHarmless() {
            UUID product = api.createProduct(10);
            UUID id = api.reserve(product, 3).id();
            api.post("/reservations/" + id + "/confirm", null);

            Response again = api.post("/reservations/" + id + "/confirm", null);

            assertThat(again.status()).isEqualTo(200);
            assertThat(again.body().path("status").asString()).isEqualTo("CONFIRMED");
            assertThat(api.product(product).path("onHand").asInt()).isEqualTo(7);
        }

        @Test
        void expiredReservationCannotBeConfirmed() {
            UUID product = api.createProduct(10);
            UUID id = api.reserve(product, 3).id();
            clock.advance(props.ttl());

            Response r = api.post("/reservations/" + id + "/confirm", null);

            assertThat(r.status()).isEqualTo(409);
            assertThat(r.code()).isEqualTo("RESERVATION_EXPIRED");
            assertThat(status(id)).isEqualTo("EXPIRED");
            JsonNode p = api.product(product);
            assertThat(p.path("reserved").asInt()).isZero();
            assertThat(p.path("onHand").asInt()).isEqualTo(10);
        }

        @Test
        void oneSecondBeforeExpiryStillWorks() {
            UUID product = api.createProduct(10);
            UUID id = api.reserve(product, 1).id();
            clock.advance(props.ttl().minusSeconds(1));

            assertThat(api.post("/reservations/" + id + "/confirm", null).status()).isEqualTo(200);
        }

        @Test
        void cancelledReservationCannotBeConfirmed() {
            UUID product = api.createProduct(10);
            UUID id = api.reserve(product, 1).id();
            api.post("/reservations/" + id + "/cancel", null);

            Response r = api.post("/reservations/" + id + "/confirm", null);

            assertThat(r.status()).isEqualTo(409);
            assertThat(r.code()).isEqualTo("RESERVATION_NOT_PENDING");
        }

        @Test
        void unknownReservationIs404() {
            Response r = api.post("/reservations/" + UUID.randomUUID() + "/confirm", null);
            assertThat(r.status()).isEqualTo(404);
            assertThat(r.code()).isEqualTo("RESERVATION_NOT_FOUND");
        }
    }

    @Nested
    class Cancel {

        @Test
        void returnsUnitsToAvailable() {
            UUID product = api.createProduct(10);
            UUID id = api.reserve(product, 4).id();

            Response r = api.post("/reservations/" + id + "/cancel", null);

            assertThat(r.status()).isEqualTo(200);
            assertThat(r.body().path("status").asString()).isEqualTo("CANCELLED");
            JsonNode p = api.product(product);
            assertThat(p.path("available").asInt()).isEqualTo(10);
            assertThat(p.path("onHand").asInt()).isEqualTo(10);
        }

        @Test
        void cancellingTwiceIsHarmlessAndDoesNotReturnUnitsTwice() {
            UUID product = api.createProduct(10);
            UUID id = api.reserve(product, 4).id();
            api.reserve(product, 1); // outra reserva, para "reserved" não ser zero por acaso
            api.post("/reservations/" + id + "/cancel", null);

            Response again = api.post("/reservations/" + id + "/cancel", null);

            assertThat(again.status()).isEqualTo(200);
            assertThat(api.product(product).path("reserved").asInt()).isEqualTo(1);
        }

        @Test
        void confirmedReservationCannotBeCancelled() {
            UUID product = api.createProduct(10);
            UUID id = api.reserve(product, 1).id();
            api.post("/reservations/" + id + "/confirm", null);

            Response r = api.post("/reservations/" + id + "/cancel", null);

            assertThat(r.status()).isEqualTo(409);
            assertThat(r.code()).isEqualTo("RESERVATION_NOT_PENDING");
            assertThat(api.product(product).path("onHand").asInt()).isEqualTo(9);
        }

        @Test
        void expiredReservationReportsExpired() {
            UUID product = api.createProduct(10);
            UUID id = api.reserve(product, 1).id();
            clock.advance(props.ttl().plusMinutes(1));

            Response r = api.post("/reservations/" + id + "/cancel", null);

            assertThat(r.status()).isEqualTo(409);
            assertThat(r.code()).isEqualTo("RESERVATION_EXPIRED");
            assertThat(api.product(product).path("reserved").asInt()).isZero();
        }
    }

    @Nested
    class Expiration {

        @Test
        void statusQueryShowsExpiredAsSoonAsTtlPasses() {
            UUID product = api.createProduct(10);
            UUID id = api.reserve(product, 2).id();
            assertThat(status(id)).isEqualTo("PENDING");

            clock.advance(props.ttl());

            assertThat(status(id)).isEqualTo("EXPIRED");
            assertThat(api.product(product).path("reserved").asInt()).isZero();
        }

        @Test
        void sweeperReturnsUnitsWithoutAnyRequest() {
            UUID product = api.createProduct(10);
            api.reserve(product, 2);
            api.reserve(product, 3);
            UUID stillValid;
            clock.advance(props.ttl().minusMinutes(1));
            stillValid = api.reserve(product, 1).id();
            clock.advance(Duration.ofMinutes(1));

            new ExpirationSweeper(service, props).sweep();

            JsonNode p = api.product(product);
            assertThat(p.path("reserved").asInt()).isEqualTo(1);
            assertThat(p.path("available").asInt()).isEqualTo(9);
            assertThat(status(stillValid)).isEqualTo("PENDING");
        }

        @Test
        void sweeperDrainsMoreThanOneBatch() {
            clock.advance(props.ttl());
            service.expireOverdue(null, 100_000); // limpa o que outros testes deixaram vencido
            UUID product = api.createProduct(1200);
            for (int i = 0; i < 12; i++) {
                api.reserve(product, 100);
            }
            clock.advance(props.ttl());
            var smallBatches = new ReservationProperties(props.ttl(), props.maxQuantity(),
                    new ReservationProperties.Sweeper(true, Duration.ofSeconds(5), 5));

            new ExpirationSweeper(service, smallBatches).sweep();

            assertThat(api.product(product).path("reserved").asInt()).isZero();
        }
    }

    @Test
    void getUnknownReservationIs404AndBadIdIs400() {
        assertThat(api.get("/reservations/" + UUID.randomUUID()).code()).isEqualTo("RESERVATION_NOT_FOUND");
        Response bad = api.get("/reservations/not-a-uuid");
        assertThat(bad.status()).isEqualTo(400);
        assertThat(bad.code()).isEqualTo("MALFORMED_REQUEST");
    }

    private String status(UUID reservation) {
        return api.get("/reservations/" + reservation).body().path("status").asString();
    }
}
