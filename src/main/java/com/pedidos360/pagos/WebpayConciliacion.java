package com.pedidos360.pagos;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class WebpayConciliacion {
  private static final Logger log = LoggerFactory.getLogger(WebpayConciliacion.class);
  private final PagoRepository repository;
  private final PagoService service;
  private final WebpayClient webpay;
  private final Clock clock;

  WebpayConciliacion(PagoRepository repository, PagoService service, WebpayClient webpay, Clock clock) {
    this.repository = repository;
    this.service = service;
    this.webpay = webpay;
    this.clock = clock;
  }

  Optional<Pago> retorno(String tokenWs, String tbkToken, String buyOrder, String sessionId) {
    boolean normal = informado(tokenWs) && !informado(tbkToken)
        && !informado(buyOrder) && !informado(sessionId);
    if (informado(tokenWs) && informado(tbkToken) && !tokenWs.equals(tbkToken)) return Optional.empty();

    String token = informado(tokenWs) ? tokenWs : tbkToken;
    var registrado = informado(token) ? repository.findFirstByTokenWebpay(token)
        : informado(buyOrder) && informado(sessionId)
            ? repository.findFirstByBuyOrderAndUsuarioIdAndTokenWebpayIsNotNullOrderByOcurrioEnDescIdDesc(
                buyOrder, sessionId)
            : Optional.<Pago>empty();

    return registrado.filter(p -> (!informado(buyOrder) || buyOrder.equals(p.getBuyOrder()))
            && (!informado(sessionId) || sessionId.equals(p.getUsuarioId())))
        .map(p -> normal ? confirmar(p) : consultar(p));
  }

  private Pago confirmar(Pago pago) {
    if (pago.getResultado() != PagoService.Resultado.PENDIENTE) return pago;
    try {
      return service.confirmarWebpay(pago.getTokenWebpay(), webpay.confirmar(pago.getTokenWebpay()));
    } catch (IllegalStateException error) {
      log.info("No se pudo confirmar el pago {}. Consultando su estado en Webpay", pago.getId());
      return consultar(pago);
    }
  }

  Pago consultar(Pago pago) {
    String token = pago.getTokenWebpay();
    if (pago.getResultado() != PagoService.Resultado.PENDIENTE || token == null) return pago;
    repository.marcarConsultaWebpay(pago.getId(), clock.instant(), PagoService.Resultado.PENDIENTE);
    try {
      return service.reconciliar(token, webpay.estado(token));
    } catch (IllegalStateException error) {
      log.warn("Webpay no entregó un estado para el pago {}", pago.getId());
      return pago;
    }
  }

  @Scheduled(fixedDelay = 60000, initialDelay = 30000)
  void recuperarPendientes() {
    Instant ahora = clock.instant();
    repository.findTop20ByFaseAndResultadoAndOcurrioEnBeforeOrderByOcurrioEn(
        "CREANDO", PagoService.Resultado.PENDIENTE, ahora.minusSeconds(120))
        .forEach(p -> service.rechazarCreacion(p.getId()));
    // Transbank conserva la consulta de estado durante siete días.
    repository.pendientesWebpay(PagoService.TarjetaDemo.WEBPAY, PagoService.Resultado.PENDIENTE,
        ahora.minusSeconds(7 * 86400L), ahora.minusSeconds(120),
        PageRequest.of(0, 10)).forEach(this::consultar);
  }

  private static boolean informado(String valor) {
    return valor != null && !valor.isBlank();
  }
}
