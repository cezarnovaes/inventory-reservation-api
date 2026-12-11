package com.cezar.inventory;

import java.time.Clock;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
@ConfigurationPropertiesScan
public class InventoryApplication {

    public static void main(String[] args) {
        SpringApplication.run(InventoryApplication.class, args);
    }

    /**
     * Toda regra de tempo (expiração) lê o relógio por aqui. Nos testes ele é trocado por um relógio
     * que avança quando o teste manda, então nenhum teste precisa dormir esperando uma reserva vencer.
     */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
