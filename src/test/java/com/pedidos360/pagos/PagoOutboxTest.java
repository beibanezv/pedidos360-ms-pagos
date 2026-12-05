package com.pedidos360.pagos;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;

import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;

class PagoOutboxTest {
  @Test
  void noPublicaPagosPendientesDeWebpay() {
    PagoRepository repository = mock(PagoRepository.class);
    @SuppressWarnings("unchecked") KafkaTemplate<String, PagoEvent> kafka = mock(KafkaTemplate.class);

    new PagoOutbox(repository, kafka, Clock.systemUTC()).enviarPendientes();

    verify(repository).findTop20ByPublicadoEnIsNullAndResultadoNotOrderByOcurrioEnAscIdAsc(
        PagoService.Resultado.PENDIENTE);
    verifyNoInteractions(kafka);
  }
}
