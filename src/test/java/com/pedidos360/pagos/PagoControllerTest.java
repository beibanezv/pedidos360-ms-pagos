package com.pedidos360.pagos;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;

@WebMvcTest(PagoController.class)
@Import({IdentityConfig.class, WebpayConciliacion.class})
class PagoControllerTest {
  @Autowired MockMvc mvc;
  @MockBean PagoRepository repository;
  @MockBean PagoService service;
  @MockBean OrdenClient ordenes;
  @MockBean WebpayClient webpay;
  @MockBean Clock clock;

  @Test
  void sinJwtNoConsultaPago() throws Exception {
    mvc.perform(get("/pagos/{id}", UUID.randomUUID())).andExpect(status().isUnauthorized());
  }

  @Test
  void noSePuedePagarUnaOrdenAjena() throws Exception {
    doThrow(new ResponseStatusException(HttpStatus.NOT_FOUND)).when(ordenes).verificarPropietario(any(), any());
    mvc.perform(post("/pagos").with(jwt()).contentType("application/json")
        .content("{\"ordenId\":\"" + UUID.randomUUID() + "\",\"tarjetaDemo\":\"APROBACION\"}"))
        .andExpect(status().isNotFound());
    org.mockito.Mockito.verifyNoInteractions(service);
  }

  @Test
  void simuladorNoProcesaUnaOrdenSinReserva() throws Exception {
    UUID orden = UUID.randomUUID();
    UUID intento = UUID.randomUUID();
    when(service.intentoSimulacion(anyString(), eq(orden))).thenReturn(intento);
    when(ordenes.claim(eq(orden), any(), eq(intento))).thenThrow(new ResponseStatusException(HttpStatus.CONFLICT));

    mvc.perform(post("/pagos").with(jwt()).contentType("application/json")
        .content("{\"ordenId\":\"" + orden + "\",\"tarjetaDemo\":\"APROBACION\"}"))
        .andExpect(status().isConflict());

    verify(ordenes).claim(eq(orden), any(), eq(intento));
    verify(service, never()).registrar(any(), anyString(), any(), anyLong(), any());
  }

  @Test
  void simuladorUsaTotalEIdentificadorDelReclamo() throws Exception {
    UUID orden = UUID.randomUUID();
    UUID intento = UUID.randomUUID();
    when(service.intentoSimulacion(anyString(), eq(orden))).thenReturn(intento);
    when(ordenes.claim(eq(orden), any(), eq(intento))).thenReturn(18990L);
    when(service.registrar(eq(intento), anyString(), eq(orden), eq(18990L), eq(PagoService.TarjetaDemo.APROBACION)))
        .thenReturn(new Pago(intento, "cliente", orden, 18990L, PagoService.TarjetaDemo.APROBACION,
            PagoService.Resultado.APROBADO, Instant.now()));

    mvc.perform(post("/pagos").with(jwt()).contentType("application/json")
        .content("{\"ordenId\":\"" + orden + "\",\"tarjetaDemo\":\"APROBACION\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.pagoId").value(intento.toString()))
        .andExpect(jsonPath("$.totalClp").value(18990));
  }

  @Test
  void noSePuedeConsultarUnPagoAjeno() throws Exception {
    mvc.perform(get("/pagos/{id}", UUID.randomUUID()).with(jwt())).andExpect(status().isNotFound());
  }

  @Test
  void rechazaDatosDeTarjetaReal() throws Exception {
    mvc.perform(post("/pagos").with(jwt()).contentType("application/json")
        .content("{\"ordenId\":\"" + UUID.randomUUID()
            + "\",\"tarjetaDemo\":\"APROBACION\",\"pan\":\"no-es-un-dato-aceptado\"}"))
        .andExpect(status().isBadRequest());
    org.mockito.Mockito.verifyNoInteractions(service, ordenes);
  }

  @Test
  void iniciaPagoConWebpayTrasClaimAtomico() throws Exception {
    UUID orden = UUID.randomUUID();
    UUID intentoId = UUID.randomUUID();
    var sesion = new WebpayClient.Crear("token-123", "https://webpay.test/pagar");
    when(service.preparar(any(), anyString(), eq(orden))).thenReturn(pendiente(intentoId, orden));
    when(ordenes.claim(eq(orden), any(), eq(intentoId))).thenReturn(18990L);
    when(webpay.crear(argThat(id -> id.startsWith("TX") && id.length() <= 26), anyString(), eq(18990L), anyString()))
        .thenReturn(sesion);

    mvc.perform(post("/pagos/webpay/iniciar").with(jwt()).contentType("application/json")
        .content("{\"ordenId\":\"" + orden + "\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.token").value("token-123"))
        .andExpect(jsonPath("$.url").value("https://webpay.test/pagar"))
        .andExpect(jsonPath("$.intentoId").value(intentoId.toString()));
    var flujo = inOrder(ordenes, service, webpay);
    flujo.verify(ordenes).verificarPropietario(eq(orden), any());
    flujo.verify(service).preparar(any(), anyString(), eq(orden));
    flujo.verify(ordenes).claim(eq(orden), any(), eq(intentoId));
    flujo.verify(service).creando(intentoId, 18990L);
    flujo.verify(webpay).crear(anyString(), anyString(), eq(18990L), anyString());
    flujo.verify(service).creada(eq(intentoId), eq(sesion), anyString());
  }

  @Test
  void noReclamaUnaOrdenSiElClienteEstaBloqueado() throws Exception {
    UUID orden = UUID.randomUUID();
    when(service.preparar(any(), anyString(), eq(orden)))
        .thenThrow(new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS));

    mvc.perform(post("/pagos/webpay/iniciar").with(jwt()).contentType("application/json")
        .content("{\"ordenId\":\"" + orden + "\"}"))
        .andExpect(status().isTooManyRequests());
    verify(ordenes, never()).claim(any(), any(), any());
    verifyNoInteractions(webpay);
  }

  @Test
  void reenviaLaSesionCreadaSinVolverALlamarAlProveedor() throws Exception {
    UUID orden = UUID.randomUUID();
    var pago = pendiente(UUID.randomUUID(), orden);
    pago.setUrlWebpay("https://webpay.test/pagar");
    pago.setFase("CREADA");
    when(clock.instant()).thenReturn(pago.getOcurrioEn());
    when(service.preparar(any(), anyString(), eq(orden))).thenReturn(pago);

    mvc.perform(post("/pagos/webpay/iniciar").with(jwt()).contentType("application/json")
        .content("{\"ordenId\":\"" + orden + "\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.token").value("token-123"))
        .andExpect(jsonPath("$.intentoId").value(pago.getId().toString()));
    verify(ordenes).claim(eq(orden), any(), eq(pago.getId()));
    verifyNoInteractions(webpay);
  }

  @Test
  void noReanudaUnaSesionSiLaOrdenEntroEnRevision() throws Exception {
    UUID orden = UUID.randomUUID();
    var pago = pendiente(UUID.randomUUID(), orden);
    pago.setUrlWebpay("https://webpay.test/pagar");
    pago.setFase("CREADA");
    when(clock.instant()).thenReturn(pago.getOcurrioEn());
    when(service.preparar(any(), anyString(), eq(orden))).thenReturn(pago);

    when(ordenes.claim(eq(orden), any(), eq(pago.getId())))
        .thenThrow(new org.springframework.web.server.ResponseStatusException(
            org.springframework.http.HttpStatus.CONFLICT));

    mvc.perform(post("/pagos/webpay/iniciar").with(jwt()).contentType("application/json")
        .content("{\"ordenId\":\"" + orden + "\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.token").doesNotExist());
    verifyNoInteractions(webpay);
  }

  @Test
  void liberaElIntentoSiFallaLaCreacionAntesDeExponerElToken() throws Exception {
    UUID orden = UUID.randomUUID();
    UUID intentoId = UUID.randomUUID();
    var pago = new Pago(intentoId, "user", orden, 0, PagoService.TarjetaDemo.WEBPAY,
        PagoService.Resultado.PENDIENTE, Instant.now());
    when(service.preparar(any(), anyString(), eq(orden))).thenReturn(pago);
    when(ordenes.claim(eq(orden), any(), eq(intentoId))).thenReturn(18990L);
    when(webpay.crear(anyString(), anyString(), anyLong(), anyString())).thenThrow(new IllegalStateException());

    mvc.perform(post("/pagos/webpay/iniciar").with(jwt()).contentType("application/json")
        .content("{\"ordenId\":\"" + orden + "\"}"))
        .andExpect(status().isServiceUnavailable());
    verify(service).rechazarCreacion(intentoId);
    verify(service, never()).creada(any(), any(), anyString());
  }

  @Test
  void retornoConfirmaYRedirigeAlFrontend() throws Exception {
    UUID orden = UUID.randomUUID();
    var pago = pendiente(UUID.randomUUID(), orden);
    when(repository.findFirstByTokenWebpay("token-123")).thenReturn(Optional.of(pago));
    when(webpay.confirmar("token-123"))
        .thenReturn(new WebpayClient.Confirmar("AUTHORIZED", "TX123", "cliente", 18990L));
    var aprobado = new Pago("cliente", orden, 18990L, PagoService.TarjetaDemo.WEBPAY,
        PagoService.Resultado.APROBADO, Instant.now());
    when(service.confirmarWebpay(eq("token-123"), any())).thenReturn(aprobado);

    mvc.perform(post("/pagos/webpay/retorno").param("token_ws", "token-123"))
        .andExpect(status().isFound())
        .andExpect(header().string("Location", containsString("resultado=APROBADO")))
        .andExpect(header().string("Location", containsString(orden.toString())));
  }

  @Test
  void repetirRetornoPorGetUsaElResultadoYaPersistido() throws Exception {
    var pago = pendiente(UUID.randomUUID(), UUID.randomUUID());
    pago.setResultado(PagoService.Resultado.APROBADO);
    when(repository.findFirstByTokenWebpay("token-123")).thenReturn(Optional.of(pago));

    mvc.perform(get("/pagos/webpay/retorno").param("token_ws", "token-123"))
        .andExpect(status().isFound())
        .andExpect(header().string("Location", containsString("resultado=APROBADO")))
        .andExpect(header().string("Location", containsString(pago.getOrdenId().toString())));
    verifyNoInteractions(webpay);
  }

  @Test
  void retornoAbortadoConsultaYNoConfirma() throws Exception {
    var pago = pendiente(UUID.randomUUID(), UUID.randomUUID());
    when(repository.findFirstByTokenWebpay("token-123")).thenReturn(Optional.of(pago));
    when(webpay.estado("token-123")).thenReturn(new WebpayClient.Estado("FAILED", (byte) -1, "TX123", "cliente", 18990L));
    when(service.reconciliar(eq("token-123"), any())).thenAnswer(invocacion -> {
      pago.setResultado(PagoService.Resultado.RECHAZADO);
      return pago;
    });

    mvc.perform(post("/pagos/webpay/retorno").param("TBK_TOKEN", "token-123")
        .param("TBK_ID_SESION", "cliente").param("TBK_ORDEN_COMPRA", "TX123"))
        .andExpect(status().isFound())
        .andExpect(header().string("Location", containsString("resultado=RECHAZADO")));
    verify(webpay, never()).confirmar(anyString());
  }

  @Test
  void timeoutSinTokenLocalizaLaTransaccionPorOrdenYSesion() throws Exception {
    var pago = pendiente(UUID.randomUUID(), UUID.randomUUID());
    when(repository.findFirstByBuyOrderAndUsuarioIdAndTokenWebpayIsNotNullOrderByOcurrioEnDescIdDesc("TX123", "cliente"))
        .thenReturn(Optional.of(pago));
    when(webpay.estado("token-123")).thenThrow(new IllegalStateException());

    mvc.perform(get("/pagos/webpay/retorno").param("TBK_ORDEN_COMPRA", "TX123")
        .param("TBK_ID_SESION", "cliente"))
        .andExpect(status().isFound())
        .andExpect(header().string("Location", containsString("resultado=PENDIENTE")))
        .andExpect(header().string("Location", containsString(pago.getOrdenId().toString())));
    verify(webpay, never()).confirmar(anyString());
  }

  @Test
  void retornoConTokenDesconocidoRedirigeConErrorSinLlamarAlProveedor() throws Exception {
    mvc.perform(post("/pagos/webpay/retorno").param("token_ws", "desconocido"))
        .andExpect(status().isFound())
        .andExpect(header().string("Location", containsString("resultado=ERROR")));
    verifyNoInteractions(webpay);
  }

  private static Pago pendiente(UUID intento, UUID orden) {
    var pago = new Pago(intento, "cliente", orden, 18990L, PagoService.TarjetaDemo.WEBPAY,
        PagoService.Resultado.PENDIENTE, Instant.now());
    pago.setTokenWebpay("token-123");
    pago.setBuyOrder("TX123");
    return pago;
  }
}
