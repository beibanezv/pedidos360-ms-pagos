package com.pedidos360.pagos;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class PagoService {
  enum TarjetaDemo { APROBACION, RECHAZO, WEBPAY }
  enum Resultado { APROBADO, RECHAZADO, BLOQUEADO, PENDIENTE }

  private static final Logger log = LoggerFactory.getLogger(PagoService.class);
  private final PagoRepository repository;
  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final PagoResueltoSalidaService salidas;

  PagoService(PagoRepository repository, JdbcTemplate jdbc, Clock clock, PagoResueltoSalidaService salidas) {
    this.repository = repository;
    this.jdbc = jdbc;
    this.clock = clock;
    this.salidas = salidas;
  }

  UUID intentoSimulacion(String usuario, UUID orden) {
    // Se conserva el ID hasta guardar un resultado. Órdenes permite repetir el claim con ese ID.
    long intentos = repository.countByOrdenIdAndUsuarioIdAndTarjetaNot(orden, usuario, TarjetaDemo.WEBPAY);
    return UUID.nameUUIDFromBytes(("simulador:" + orden + ":" + intentos).getBytes(StandardCharsets.UTF_8));
  }

  @Transactional
  public Pago registrar(UUID intento, String usuario, UUID orden, long total, TarjetaDemo tarjeta) {
    if (total <= 0) throw new IllegalArgumentException("El total debe ser positivo");
    // Los dos espacios de llaves no se solapan; cada réplica mantiene el mismo orden de bloqueo.
    bloquear(360, orden.hashCode());
    bloquear(363, intento.hashCode());
    var pagado = repository.findFirstByOrdenIdAndUsuarioIdAndResultado(orden, usuario, Resultado.APROBADO);
    if (pagado.isPresent()) return pagado.get();
    var previo = repository.findById(intento);
    if (previo.isPresent()) {
      Pago pago = previo.get();
      if (!orden.equals(pago.getOrdenId()) || !usuario.equals(pago.getUsuarioId())) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "El intento ya está en uso");
      }
      return pago;
    }
    bloquear(361, tarjeta.ordinal());
    Instant ahora = clock.instant();
    boolean bloqueado = repository.countByTarjetaAndOcurrioEnAfterAndResultadoNot(
        tarjeta, ahora.minusSeconds(10), Resultado.BLOQUEADO) >= 3;
    Resultado resultado = bloqueado ? Resultado.BLOQUEADO
        : tarjeta == TarjetaDemo.APROBACION ? Resultado.APROBADO : Resultado.RECHAZADO;
    var pago = repository.save(new Pago(intento, usuario, orden, total, tarjeta, resultado, ahora));
    salidas.registrar(pago);
    if (bloqueado) log.warn("Alerta antifraude: cuarto intento en 10 s, pago={}, orden={}", pago.getId(), orden);
    return pago;
  }

  /** Los reintentos conservan el ID del intento que aún controla la reserva. */
  @Transactional
  public Pago preparar(UUID intentoId, String usuario, UUID orden) {
    bloquear(360, orden.hashCode());
    if (repository.findFirstByOrdenIdAndUsuarioIdAndResultado(orden, usuario, Resultado.APROBADO).isPresent()) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "La orden ya está pagada");
    }
    bloquear(363, intentoId.hashCode());
    var anterior = repository.findById(intentoId);
    if (anterior.isPresent()) {
      Pago pago = anterior.get();
      if (!orden.equals(pago.getOrdenId()) || !usuario.equals(pago.getUsuarioId())
          || pago.getTarjeta() != TarjetaDemo.WEBPAY || pago.getResultado() != Resultado.PENDIENTE) {
        throw new ResponseStatusException(HttpStatus.CONFLICT, "El intento ya está en uso");
      }
      return pago;
    }
    var pendiente = repository.findFirstByOrdenIdAndUsuarioIdAndTarjetaAndResultadoOrderByOcurrioEnDescIdDesc(
        orden, usuario, TarjetaDemo.WEBPAY, Resultado.PENDIENTE);
    if (pendiente.isPresent()) return pendiente.get();

    // Webpay no expone la tarjeta antes de la autorización. Limitamos inicios por comprador.
    bloquear(362, usuario.hashCode());
    Instant ahora = clock.instant();
    if (repository.countByUsuarioIdAndTarjetaAndOcurrioEnAfter(usuario, TarjetaDemo.WEBPAY,
        ahora.minusSeconds(10)) >= 3) {
      throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
          "Demasiados intentos de pago. Espera unos segundos antes de volver a intentar.");
    }
    var pago = new Pago(intentoId, usuario, orden, 0L, TarjetaDemo.WEBPAY, Resultado.PENDIENTE, ahora);
    pago.setFase("PRE_CLAIM");
    return repository.save(pago);
  }

  @Transactional
  public void creando(UUID intentoId, long total) {
    if (total <= 0) throw new IllegalArgumentException("El total debe ser positivo");
    Pago pago = repository.bloquearIntento(intentoId).orElseThrow();
    if (pago.getResultado() != Resultado.PENDIENTE
        || (!"PRE_CLAIM".equals(pago.getFase()) && !"CLAIMADA".equals(pago.getFase()))) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "Ya se está iniciando este pago");
    }
    pago.setTotalClp(total);
    pago.setFase("CREANDO");
  }

  @Transactional
  public void creada(UUID intentoId, WebpayClient.Crear sesion, String buyOrder) {
    Pago pago = repository.bloquearIntento(intentoId).orElseThrow();
    if (!"CREANDO".equals(pago.getFase()) || pago.getResultado() != Resultado.PENDIENTE) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "El inicio del pago ya venció");
    }
    pago.setTokenWebpay(sesion.token());
    pago.setUrlWebpay(sesion.url());
    pago.setBuyOrder(buyOrder);
    pago.setFase("CREADA");
  }

  @Transactional
  public void rechazarCreacion(UUID intentoId) {
    Pago pago = repository.bloquearIntento(intentoId).orElseThrow();
    if ("CREANDO".equals(pago.getFase()) && pago.getResultado() == Resultado.PENDIENTE
        && pago.getTokenWebpay() == null) {
      // La creación solo inicia una sesión. El navegador recibe el token después de guardarlo.
      resolver(pago, Resultado.RECHAZADO);
    }
  }

  /** Aplica únicamente un estado definitivo de la transacción registrada. */
  @Transactional
  public Pago confirmarWebpay(String token, WebpayClient.Confirmar respuesta) {
    var pago = repository.bloquearTokenWebpay(token)
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Transacción Webpay no encontrada"));
    if (pago.getResultado() != Resultado.PENDIENTE) return pago;
    boolean coherente = pago.getBuyOrder().equals(respuesta.buyOrder())
        && pago.getUsuarioId().equals(respuesta.sessionId())
        && pago.getTotalClp() == respuesta.amount();
    if (!coherente || respuesta.status() == null) {
      log.warn("Respuesta de Webpay incoherente para el pago {}", pago.getId());
      return pago;
    }
    return switch (respuesta.status()) {
      case "AUTHORIZED", "CAPTURED" -> respuesta.responseCode() == 0 ? resolver(pago, Resultado.APROBADO) : pago;
      case "FAILED", "REVERSED", "NULLIFIED" -> resolver(pago, Resultado.RECHAZADO);
      default -> pago;
    };
  }

  /** status(token) es autoritativo y usa las mismas reglas del callback. */
  @Transactional
  public Pago reconciliar(String token, WebpayClient.Estado estado) {
    return confirmarWebpay(token, new WebpayClient.Confirmar(estado.status(), estado.responseCode(),
        estado.buyOrder(), estado.sessionId(), estado.amount()));
  }

  private Pago resolver(Pago pago, Resultado resultado) {
    pago.setResultado(resultado);
    var guardado = repository.save(pago);
    salidas.registrar(guardado);
    return guardado;
  }

  private void bloquear(int dominio, int clave) {
    jdbc.query("select pg_advisory_xact_lock(?, ?)", rs -> {}, dominio, clave);
  }
}
