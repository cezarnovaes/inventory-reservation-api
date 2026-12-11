package com.cezar.inventory;

import org.springframework.boot.SpringApplication;

import com.cezar.inventory.support.Containers;

/** Roda a aplicação pela IDE com um PostgreSQL descartável, sem docker compose: {@code ./mvnw spring-boot:test-run}. */
class TestInventoryApplication {

    public static void main(String[] args) {
        SpringApplication.from(InventoryApplication::main).with(Containers.class).run(args);
    }
}
