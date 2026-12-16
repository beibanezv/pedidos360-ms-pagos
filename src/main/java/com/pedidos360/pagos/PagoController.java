package com.pedidos360.pagos;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/pagos")
class PagoController {
  private final PagoRepository repository;
  private final PagoService service;
  private final OrdenClient ordenes;
  private final WebpayClient webpay;
  private final WebpayConciliacion conciliacion;
  private final Clock clock;
  private final String returnUrl;
  private final String frontendUrl;

  PagoController(PagoRepository repository, PagoService service, OrdenClient ordenes, WebpayClient webpay,
      WebpayConciliacion conciliacion, Clock clock,
      @Value("${webpay.return-url:http://localhost:8089/pagos/webpay/retorno}") String returnUrl,
      @Value("${webpay.frontend-url:http://localhost:4200}") String frontendUrl) {
    this.repository = repository;
    this.service = service;
    this.ordenes = ordenes;
    this.webpay = webpay;
    this.conciliacion = conciliacion;
    this.clock = clock;
    this.returnUrl = returnUrl;
    this.frontendUrl = frontendUrl;
  }

  @PostMapping
  PagoDto pagar(@Valid @RequestBody Solicitud solicitud, @AuthenticationPrincipal Jwt jwt) {
    String usuario = IdentityConfig.usuario(jwt);
    UUID orden = solicitud.ordenId();
    var tarjeta = solicitud.tarjetaDemo();
    if (tarjeta == PagoService.TarjetaDemo.WEBPAY) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecciona una tarjeta de simulación");
    }
    ordenes.verificarPropietario(orden, jwt);
    var aprobado = repository.findFirstByOrdenIdAndUsuarioIdAndResultado(orden, usuario, PagoService.Resultado.APROBADO);
    if (aprobado.isPresent()) return dto(aprobado.get());

    UUID intento = service.intentoSimulacion(usuario, orden);
    long total = ordenes.claim(orden, jwt, intento);
    return dto(service.registrar(intento, usuario, orden, total, tarjeta));
  }

  @GetMapping("/{ordenId}")
  PagoDto consultar(@PathVariable UUID ordenId, @AuthenticationPrincipal Jwt jwt) {
    String usuario = IdentityConfig.usuario(jwt);
    return repository.findFirstByOrdenIdAndUsuarioIdAndResultado(ordenId, usuario, PagoService.Resultado.APROBADO)
        .or(() -> repository.findFirstByOrdenIdAndUsuarioIdOrderByOcurrioEnDescIdDesc(ordenId, usuario))
        .map(conciliacion::consultar)
        .map(PagoController::dto)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Pago no encontrado"));
  }

  @PostMapping("/webpay/iniciar")
  ResponseEntity<Map<String, String>> iniciarWebpay(@Valid @RequestBody SolicitudWebpay solicitud,
      @AuthenticationPrincipal Jwt jwt) {
    UUID ordenId = solicitud.ordenId();
    String usuario = IdentityConfig.usuario(jwt);
    ordenes.verificarPropietario(ordenId, jwt);
    UUID solicitado = solicitud.intentoId() == null ? UUID.randomUUID() : solicitud.intentoId();
    Pago intento = service.preparar(solicitado, usuario, ordenId);
    UUID intentoId = intento.getId();
    if ("CREADA".equals(intento.getFase())) {
      if (intento.getUrlWebpay() == null || intento.getOcurrioEn().isBefore(clock.instant().minusSeconds(300))) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "El pago sigue en verificación");
      }
      // El mismo intento es idempotente, pero la orden puede haber entrado en revisi�n.
      ordenes.claim(ordenId, jwt, intentoId);
      return redireccionWebpay(intentoId, new WebpayClient.Crear(intento.getTokenWebpay(), intento.getUrlWebpay()));
    }

    // Órdenes entrega el monto de la reserva y admite repetir el claim con el mismo intento.
    long total = ordenes.claim(ordenId, jwt, intentoId);
    service.creando(intentoId, total);
    String buyOrder = "TX" + intentoId.toString().replace("-", "").substring(0, 22);
    WebpayClient.Crear creada;
    try {
      creada = webpay.crear(buyOrder, usuario, total, returnUrl);
    } catch (IllegalStateException error) {
      service.rechazarCreacion(intentoId);
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "No se pudo iniciar Webpay");
    }
    service.creada(intentoId, creada, buyOrder);
    return redireccionWebpay(intentoId, creada);
  }

  private static ResponseEntity<Map<String, String>> redireccionWebpay(UUID intentoId, WebpayClient.Crear sesion) {
    return ResponseEntity.ok(Map.of("url", sesion.url(), "token", sesion.token(),
        "intentoId", intentoId.toString()));
  }

  @RequestMapping(value = "/webpay/retorno", method = {RequestMethod.GET, RequestMethod.POST})
  ResponseEntity<Void> retorno(@RequestParam(value = "token_ws", required = false) String tokenWs,
      @RequestParam(value = "TBK_TOKEN", required = false) String tbkToken,
      @RequestParam(value = "TBK_ORDEN_COMPRA", required = false) String buyOrder,
      @RequestParam(value = "TBK_ID_SESION", required = false) String sessionId) {
    var pago = conciliacion.retorno(tokenWs, tbkToken, buyOrder, sessionId);
    String destino = frontendUrl + "/pago/resultado?resultado="
        + pago.map(p -> p.getResultado().name() + "&ordenId=" + p.getOrdenId()).orElse("ERROR");
    return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(destino)).build();
  }

  private static PagoDto dto(Pago pago) {
    var evento = pago.evento();
    return new PagoDto(evento.eventoId(), evento.ordenId(), evento.resultado(), evento.totalClp(), evento.ocurrioEn());
  }

  record Solicitud(@NotNull UUID ordenId, @NotNull PagoService.TarjetaDemo tarjetaDemo) {}
  record SolicitudWebpay(@NotNull UUID ordenId, UUID intentoId) {}
  record PagoDto(UUID pagoId, UUID ordenId, PagoService.Resultado resultado, long totalClp, Instant ocurrioEn) {}
}
