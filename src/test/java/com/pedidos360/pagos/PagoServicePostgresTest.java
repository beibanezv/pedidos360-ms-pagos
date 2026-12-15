package com.pedidos360.pagos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.pedidos360.pagos.messaging.PagoResueltoSalidaRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({PagoService.class, PagoResueltoSalidaService.class, PagoServicePostgresTest.FixedClock.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@EnabledIfEnvironmentVariable(named = "P360_TEST_POSTGRES_URL", matches = ".+")
@TestPropertySource(properties = "spring.datasource.url=${P360_TEST_POSTGRES_URL}")
class PagoServicePostgresTest {
  @Autowired PagoService service;
  @Autowired PagoRepository repository;
  @Autowired PagoResueltoSalidaRepository salidas;

  @Test
  void cuatroIntentosConcurrentesSoloPermitenTres() throws Exception {
    repository.deleteAllInBatch();
    var start = new CountDownLatch(1);
    var tasks = new ArrayList<Future<PagoService.Resultado>>();
    var pool = Executors.newFixedThreadPool(4);
    try {
      for (int i = 0; i < 4; i++) {
        tasks.add(pool.submit(() -> {
          start.await();
          return service.registrar(UUID.randomUUID(), "comprador", UUID.randomUUID(), 18990L, PagoService.TarjetaDemo.RECHAZO)
              .getResultado();
        }));
      }
      start.countDown();
      var resultados = new ArrayList<PagoService.Resultado>();
      for (var task : tasks) resultados.add(task.get(10, TimeUnit.SECONDS));
      assertThat(resultados).containsExactlyInAnyOrder(
          PagoService.Resultado.RECHAZADO, PagoService.Resultado.RECHAZADO,
          PagoService.Resultado.RECHAZADO, PagoService.Resultado.BLOQUEADO);
      assertThat(repository.count()).isEqualTo(4);
      var bloqueo = repository.findAll().stream().filter(p -> p.getResultado() == PagoService.Resultado.BLOQUEADO)
          .findFirst().orElseThrow();
      assertThat(salidas.findById(PagoResueltoSalidaService.eventoId(bloqueo.getId())).orElseThrow().getResultado())
          .isEqualTo("RECHAZADO");
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void reintentarUnaOrdenPagadaNoDuplicaCobro() {
    repository.deleteAllInBatch();
    UUID id = UUID.randomUUID();
    var primero = service.registrar(UUID.randomUUID(), "comprador", id, 18990L, PagoService.TarjetaDemo.APROBACION);
    var repetido = service.registrar(UUID.randomUUID(), "comprador", id, 18990L, PagoService.TarjetaDemo.APROBACION);
    assertThat(repetido.getId()).isEqualTo(primero.getId());
    assertThat(repository.count()).isEqualTo(1);
  }

  @Test
  void losIntentosExpiranYLosBloqueosNoExtiendenLaVentana() {
    repository.deleteAllInBatch();
    var ahora = Instant.parse("2026-11-23T12:00:00Z");
    var tarjeta = PagoService.TarjetaDemo.RECHAZO;
    for (int i = 0; i < 3; i++) {
      repository.save(new Pago("comprador", UUID.randomUUID(), 18990L, tarjeta,
          PagoService.Resultado.RECHAZADO, ahora.minusSeconds(10)));
      repository.save(new Pago("comprador", UUID.randomUUID(), 18990L, tarjeta,
          PagoService.Resultado.BLOQUEADO, ahora.minusSeconds(1)));
    }
    assertThat(service.registrar(UUID.randomUUID(), "comprador", UUID.randomUUID(), 18990L, tarjeta).getResultado())
        .isEqualTo(PagoService.Resultado.RECHAZADO);
  }

  @Test
  void reintentaElMismoReclamoHastaRegistrarElResultado() {
    repository.deleteAllInBatch();
    UUID orden = UUID.randomUUID();
    UUID intento = service.intentoSimulacion("comprador", orden);
    assertThat(service.intentoSimulacion("comprador", orden)).isEqualTo(intento);

    var primero = service.registrar(intento, "comprador", orden, 18990L, PagoService.TarjetaDemo.RECHAZO);
    var repetido = service.registrar(intento, "comprador", orden, 18990L, PagoService.TarjetaDemo.RECHAZO);

    assertThat(primero.getId()).isEqualTo(intento);
    assertThat(repetido.getId()).isEqualTo(intento);
    assertThat(repository.count()).isEqualTo(1);
    var salida = salidas.findById(PagoResueltoSalidaService.eventoId(intento)).orElseThrow();
    assertThat(salida.getIntentoId()).isEqualTo(intento);
    assertThat(salida.getOrdenId()).isEqualTo(orden);
    assertThat(service.intentoSimulacion("comprador", orden)).isNotEqualTo(intento);
  }

  @Test
  void pendientesAntiguosNoOcultanUnBloqueo() {
    repository.deleteAllInBatch();
    Instant ahora = Instant.parse("2026-11-23T12:00:00Z");
    var pendientes = new ArrayList<Pago>();
    for (int i = 0; i < 20; i++) {
      pendientes.add(new Pago("comprador", UUID.randomUUID(), 18990L, PagoService.TarjetaDemo.WEBPAY,
          PagoService.Resultado.PENDIENTE, ahora.minusSeconds(60)));
    }
    repository.saveAll(pendientes);
    var bloqueo = repository.save(new Pago("comprador", UUID.randomUUID(), 18990L,
        PagoService.TarjetaDemo.RECHAZO, PagoService.Resultado.BLOQUEADO, ahora));
    @SuppressWarnings("unchecked")
    KafkaTemplate<String, PagoEvent> kafka = mock(KafkaTemplate.class);
    when(kafka.send(eq("p360.pagos.v1"), eq("comprador"), any(PagoEvent.class)))
        .thenReturn(CompletableFuture.completedFuture(null));

    new PagoOutbox(repository, kafka, Clock.fixed(ahora, ZoneOffset.UTC)).enviarPendientes();

    verify(kafka).send("p360.pagos.v1", "comprador", bloqueo.evento());
  }

  @TestConfiguration
  static class FixedClock {
    @Bean Clock clock() { return Clock.fixed(Instant.parse("2026-11-23T12:00:00Z"), ZoneOffset.UTC); }
  }
}
