package com.pedidos360.pagos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.pedidos360.pagos.messaging.PagoResueltoSalida;
import com.pedidos360.pagos.messaging.PagoResueltoSalidaRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

class PagoServiceWebpayTest {
  private final PagoRepository repository = mock(PagoRepository.class);
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final PagoResueltoSalidaRepository salidas = mock(PagoResueltoSalidaRepository.class);
  private final Clock clock = Clock.fixed(Instant.parse("2026-11-24T12:00:00Z"), ZoneOffset.UTC);
  private final PagoService service = new PagoService(repository, jdbc, clock,
      new PagoResueltoSalidaService(salidas, clock));

  @BeforeEach
  void aceptarPagos() {
    when(repository.save(any(Pago.class))).thenAnswer(invocation -> invocation.getArgument(0));
  }

  @Test
  void guardaPagoPendienteConElTokenDeWebpay() {
    var pago = service.preparar(UUID.randomUUID(), "cliente", UUID.randomUUID());
    when(repository.bloquearIntento(pago.getId())).thenReturn(Optional.of(pago));

    service.creando(pago.getId(), 18990L);
    service.creada(pago.getId(), new WebpayClient.Crear("token-abc", "https://webpay.test/pagar"), "TX123");

    assertThat(pago.getResultado()).isEqualTo(PagoService.Resultado.PENDIENTE);
    assertThat(pago.getTotalClp()).isEqualTo(18990L);
    assertThat(pago.getTokenWebpay()).isEqualTo("token-abc");
    assertThat(pago.getBuyOrder()).isEqualTo("TX123");
  }

  @Test
  void bloqueaAlCuartoInicioDelMismoCompradorEnDiezSegundos() {
    when(repository.countByUsuarioIdAndTarjetaAndOcurrioEnAfter("cliente",
        PagoService.TarjetaDemo.WEBPAY, clock.instant().minusSeconds(10))).thenReturn(3L);
    org.mockito.Mockito.clearInvocations(repository);

    assertThatThrownBy(() -> service.preparar(UUID.randomUUID(), "cliente", UUID.randomUUID()))
        .isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(429));
    verify(repository, never()).save(any());
  }

  @Test
  void reutilizaElIntentoEnCursoAunqueElNavegadorHayaPerdidoElId() {
    var pago = service.preparar(UUID.randomUUID(), "cliente", UUID.randomUUID());
    when(repository.findFirstByOrdenIdAndUsuarioIdAndTarjetaAndResultadoOrderByOcurrioEnDescIdDesc(
        pago.getOrdenId(), "cliente", PagoService.TarjetaDemo.WEBPAY, PagoService.Resultado.PENDIENTE))
        .thenReturn(Optional.of(pago));

    assertThat(service.preparar(UUID.randomUUID(), "cliente", pago.getOrdenId())).isSameAs(pago);
  }

  @Test
  void dosIniciosConElMismoIdSoloCreanUnaSesion() {
    var pago = service.preparar(UUID.randomUUID(), "cliente", UUID.randomUUID());
    when(repository.bloquearIntento(pago.getId())).thenReturn(Optional.of(pago));

    service.creando(pago.getId(), 18990L);
    assertThatThrownBy(() -> service.creando(pago.getId(), 18990L))
        .isInstanceOfSatisfying(ResponseStatusException.class,
            error -> assertThat(error.getStatusCode().value()).isEqualTo(409));
  }

  @Test
  void respuestaIncoherenteNoCierraElPago() {
    UUID orden = UUID.randomUUID();
    var pendiente = new Pago("cliente", orden, 18990L, PagoService.TarjetaDemo.WEBPAY,
        PagoService.Resultado.PENDIENTE, clock.instant());
    pendiente.setTokenWebpay("token-abc");
    pendiente.setBuyOrder(orden.toString());
    when(repository.bloquearTokenWebpay("token-abc")).thenReturn(Optional.of(pendiente));
    when(repository.save(any(Pago.class))).thenAnswer(invocation -> invocation.getArgument(0));

    var pago = service.confirmarWebpay("token-abc",
        new WebpayClient.Confirmar("AUTHORIZED", UUID.randomUUID().toString(), "cliente", 18990L));

    // G0 §7.3: discordancia con AUTHORIZED no es un rechazo verificado.
    assertThat(pago.getResultado()).isEqualTo(PagoService.Resultado.PENDIENTE);
  }

  @Test
  void inicializadaNoEsResultadoDefinitivo() {
    UUID orden = UUID.randomUUID();
    var pendiente = new Pago("cliente", orden, 18990L, PagoService.TarjetaDemo.WEBPAY,
        PagoService.Resultado.PENDIENTE, clock.instant());
    pendiente.setTokenWebpay("token-abc");
    pendiente.setBuyOrder(orden.toString());
    when(repository.bloquearTokenWebpay("token-abc")).thenReturn(Optional.of(pendiente));
    when(repository.save(any(Pago.class))).thenAnswer(invocation -> invocation.getArgument(0));

    var pago = service.confirmarWebpay("token-abc",
        new WebpayClient.Confirmar("INITIALIZED", orden.toString(), "cliente", 18990L));

    assertThat(pago.getResultado()).isEqualTo(PagoService.Resultado.PENDIENTE);
  }

  @Test
  void authorizedConResponseCodeDistintoDeCeroNoAprueba() {
    UUID orden = UUID.randomUUID();
    var pendiente = new Pago("cliente", orden, 18990L, PagoService.TarjetaDemo.WEBPAY,
        PagoService.Resultado.PENDIENTE, clock.instant());
    pendiente.setTokenWebpay("token-abc");
    pendiente.setBuyOrder(orden.toString());
    when(repository.bloquearTokenWebpay("token-abc")).thenReturn(Optional.of(pendiente));
    when(repository.save(any(Pago.class))).thenAnswer(invocation -> invocation.getArgument(0));

    var pago = service.confirmarWebpay("token-abc",
        new WebpayClient.Confirmar("AUTHORIZED", (byte) 1, orden.toString(), "cliente", 18990L));

    assertThat(pago.getResultado()).isEqualTo(PagoService.Resultado.PENDIENTE);
  }

  @Test
  void resultadoDefinitivoDejaSalidaRabbitConEventoIdEstable() {
    UUID orden = UUID.randomUUID();
    var pendiente = new Pago("cliente", orden, 18990L, PagoService.TarjetaDemo.WEBPAY,
        PagoService.Resultado.PENDIENTE, clock.instant());
    pendiente.setTokenWebpay("token-abc");
    pendiente.setBuyOrder(orden.toString());
    when(repository.bloquearTokenWebpay("token-abc")).thenReturn(Optional.of(pendiente));
    when(repository.save(any(Pago.class))).thenAnswer(invocation -> invocation.getArgument(0));
    when(salidas.save(any(PagoResueltoSalida.class))).thenAnswer(invocation -> invocation.getArgument(0));

    var pago = service.confirmarWebpay("token-abc",
        new WebpayClient.Confirmar("AUTHORIZED", (byte) 0, orden.toString(), "cliente", 18990L));

    ArgumentCaptor<PagoResueltoSalida> captor = ArgumentCaptor.forClass(PagoResueltoSalida.class);
    verify(salidas).save(captor.capture());
    var salida = captor.getValue();
    assertThat(salida.getEventoId()).isEqualTo(PagoResueltoSalidaService.eventoId(pago.getId()));
    assertThat(salida.getIntentoId()).isEqualTo(pago.getId());
    assertThat(salida.getOrdenId()).isEqualTo(orden);
    assertThat(salida.getUsuarioId()).isEqualTo("cliente");
    assertThat(salida.getResultado()).isEqualTo("APROBADO");
    assertThat(salida.getOcurrioEn()).isEqualTo(clock.instant());
    assertThat(salida.getEnviadoEn()).isNull();
  }

  @Test
  void statusAutoritativoReconciliaConCorrelaciones() {
    UUID orden = UUID.randomUUID();
    var pendiente = new Pago("cliente", orden, 18990L, PagoService.TarjetaDemo.WEBPAY,
        PagoService.Resultado.PENDIENTE, clock.instant());
    pendiente.setTokenWebpay("token-abc");
    pendiente.setBuyOrder("TX123");
    when(repository.bloquearTokenWebpay("token-abc")).thenReturn(Optional.of(pendiente));
    when(repository.save(any(Pago.class))).thenAnswer(invocation -> invocation.getArgument(0));
    when(salidas.save(any(PagoResueltoSalida.class))).thenAnswer(invocation -> invocation.getArgument(0));

    var pago = service.reconciliar("token-abc",
        new WebpayClient.Estado("AUTHORIZED", (byte) 0, "TX123", "cliente", 18990L));

    assertThat(pago.getResultado()).isEqualTo(PagoService.Resultado.APROBADO);
    verify(salidas).save(any(PagoResueltoSalida.class));
  }

  @Test
  void confirmaRespuestaCoherente() {
    UUID orden = UUID.randomUUID();
    var pendiente = new Pago("cliente", orden, 18990L, PagoService.TarjetaDemo.WEBPAY,
        PagoService.Resultado.PENDIENTE, clock.instant());
    pendiente.setTokenWebpay("token-abc");
    pendiente.setBuyOrder(orden.toString());
    when(repository.bloquearTokenWebpay("token-abc")).thenReturn(Optional.of(pendiente));
    when(repository.save(any(Pago.class))).thenAnswer(invocation -> invocation.getArgument(0));

    var pago = service.confirmarWebpay("token-abc",
        new WebpayClient.Confirmar("AUTHORIZED", orden.toString(), "cliente", 18990L));

    assertThat(pago.getResultado()).isEqualTo(PagoService.Resultado.APROBADO);
  }
}
