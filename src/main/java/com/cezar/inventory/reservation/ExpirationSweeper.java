package com.cezar.inventory.reservation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * De tempos em tempos (padrão: 5 s) devolve ao estoque as unidades de reservas vencidas.
 * <p>
 * É seguro rodar em várias instâncias ao mesmo tempo: a transição PENDING → EXPIRED é condicional,
 * então se duas instâncias pegarem a mesma reserva, só uma devolve as unidades. O custo de várias
 * instâncias é só trabalho repetido (ver docs/GUIA.md, "100 vezes mais requisições").
 * <p>
 * Ele não é a única forma de expirar: {@link ReservationService#get} e a falta de estoque em
 * {@link ReservationService#reserve} também expiram na hora. O expirador é o que garante que as
 * unidades voltem mesmo que ninguém consulte nem tente comprar aquele produto.
 */
@Component
@EnableScheduling
@ConditionalOnProperty(name = "inventory.reservation.sweeper.enabled", havingValue = "true")
public class ExpirationSweeper {

    private static final Logger log = LoggerFactory.getLogger(ExpirationSweeper.class);
    private static final int MAX_BATCHES_PER_RUN = 20;

    private final ReservationService service;
    private final ReservationProperties props;

    public ExpirationSweeper(ReservationService service, ReservationProperties props) {
        this.service = service;
        this.props = props;
    }

    @Scheduled(fixedDelayString = "${inventory.reservation.sweeper.interval}")
    public void sweep() {
        int batch = props.sweeper().batchSize();
        int total = 0;
        try {
            // Esvazia o acúmulo em lotes, com teto por rodada para não monopolizar o banco
            for (int i = 0; i < MAX_BATCHES_PER_RUN; i++) {
                int expired = service.expireOverdue(null, batch);
                total += expired;
                if (expired < batch) {
                    break;
                }
            }
        } catch (RuntimeException e) {
            // Banco fora do ar, por exemplo. Registra e tenta na próxima rodada, sem matar o agendador.
            log.error("Falha ao expirar reservas; nova tentativa na próxima rodada", e);
        }
        if (total > 0) {
            log.info("Expirador devolveu as unidades de {} reserva(s)", total);
        }
    }
}
