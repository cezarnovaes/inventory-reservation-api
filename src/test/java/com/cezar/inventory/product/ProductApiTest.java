package com.cezar.inventory.product;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.cezar.inventory.support.Api.Response;
import com.cezar.inventory.support.IntegrationTest;

class ProductApiTest extends IntegrationTest {

    @Test
    void createAndReadAvailability() {
        String sku = "TSHIRT-" + UUID.randomUUID();
        Response created = api.post("/products", Map.of("sku", sku, "name", "Camiseta", "initialQuantity", 5));

        assertThat(created.status()).isEqualTo(201);
        assertThat(created.raw().headers().firstValue("Location")).hasValue("/products/" + created.id());

        var p = api.product(created.id());
        assertThat(p.path("sku").asString()).isEqualTo(sku);
        assertThat(p.path("onHand").asInt()).isEqualTo(5);
        assertThat(p.path("reserved").asInt()).isZero();
        assertThat(p.path("available").asInt()).isEqualTo(5);
    }

    @Test
    void duplicateSkuIs409() {
        String sku = "DUP-" + UUID.randomUUID();
        api.post("/products", Map.of("sku", sku, "name", "A", "initialQuantity", 1));

        Response r = api.post("/products", Map.of("sku", sku, "name", "B", "initialQuantity", 1));

        assertThat(r.status()).isEqualTo(409);
        assertThat(r.code()).isEqualTo("DUPLICATE_SKU");
    }

    @Test
    void invalidProductListsEveryProblem() {
        Response r = api.post("/products", Map.of("sku", "tem espaço", "name", "", "initialQuantity", -1));

        assertThat(r.status()).isEqualTo(400);
        assertThat(r.code()).isEqualTo("VALIDATION_FAILED");
        assertThat(r.body().path("errors").valueStream().map(e -> e.path("field").asString()))
                .containsExactlyInAnyOrder("sku", "name", "initialQuantity");
    }

    @Test
    void restockAddsUnitsAndKeepsReservations() {
        UUID product = api.createProduct(2);
        api.reserve(product, 2);

        Response r = api.post("/products/" + product + "/restock", Map.of("quantity", 3));

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().path("onHand").asInt()).isEqualTo(5);
        assertThat(r.body().path("reserved").asInt()).isEqualTo(2);
        assertThat(r.body().path("available").asInt()).isEqualTo(3);
    }

    @Test
    void restockUnknownProductIs404() {
        Response r = api.post("/products/" + UUID.randomUUID() + "/restock", Map.of("quantity", 3));
        assertThat(r.status()).isEqualTo(404);
        assertThat(r.code()).isEqualTo("PRODUCT_NOT_FOUND");
    }

    @Test
    void listIsPaginated() {
        api.createProduct(1);
        api.createProduct(1);

        Response r = api.get("/products?page=0&size=1");

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.body().path("items").size()).isEqualTo(1);
        assertThat(r.body().path("total").asLong()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void pageSizeAboveLimitIs400() {
        Response r = api.get("/products?size=1000");
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.code()).isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void databaseRefusesNegativeStockEvenIfCodeTried() {
        // A CHECK é a rede de proteção: um UPDATE errado que passasse pelo código ainda seria recusado
        UUID product = api.createProduct(1);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                jdbc.sql("UPDATE product SET reserved = 2 WHERE id = :id").param("id", product).update())
                .hasMessageContaining("product_reserved_within_stock");
    }

    @Test
    void unexpectedDatabaseErrorIs500WithoutInternals() {
        // Estoque perto do limite do INTEGER: somar mais estoura no banco ("integer out of range"), um erro não previsto
        UUID product = api.createProduct(1);
        jdbc.sql("UPDATE product SET on_hand = 2147483000 WHERE id = :id").param("id", product).update();

        Response r = api.post("/products/" + product + "/restock", Map.of("quantity", 1_000_000));

        assertThat(r.status()).isEqualTo(500);
        assertThat(r.code()).isEqualTo("INTERNAL_ERROR");
        assertThat(r.raw().body()).doesNotContain("integer", "SQL", "Exception");
    }
}
