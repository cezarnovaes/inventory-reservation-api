package com.cezar.inventory.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** PostgreSQL de verdade, num container descartável: os testes de concorrência só valem contra o banco real. */
@TestConfiguration(proxyBeanMethods = false)
public class Containers {

    // A mesma imagem (por digest) do compose.yaml: os testes provam a versão que a demo roda
    public static final String POSTGRES = "postgres:18-alpine@sha256:4239b4eefbca93fc6c8acc998198c6fdccfdf74d1c05f4aebf882998bdc01411";

    @Bean
    @ServiceConnection
    PostgreSQLContainer postgres() {
        return new PostgreSQLContainer(DockerImageName.parse(POSTGRES).asCompatibleSubstituteFor("postgres"));
    }
}
