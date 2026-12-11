package com.cezar.inventory.support;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;

import tools.jackson.databind.json.JsonMapper;

/**
 * Base dos testes de integração: aplicação inteira numa porta aleatória + PostgreSQL em container.
 * O contexto é o mesmo para todas as classes (o Spring guarda em cache), então o container sobe uma vez só.
 * Cada teste cria seus próprios produtos (SKU aleatório), então não precisa limpar o banco entre testes.
 * O expirador agendado fica desligado: os testes chamam a expiração quando querem, com o relógio na mão.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "inventory.reservation.sweeper.enabled=false")
@Import({Containers.class, IntegrationTest.TestClock.class})
public abstract class IntegrationTest {

    @Value("${local.server.port}")
    private int port;

    @Autowired
    private JsonMapper json;

    @Autowired
    protected MutableClock clock;

    @Autowired
    protected JdbcClient jdbc;

    protected Api api;

    @BeforeEach
    void setUpApi() {
        api = new Api(port, json);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClock {
        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock();
        }
    }
}
