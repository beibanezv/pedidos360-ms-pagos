package com.pedidos360.pagos;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

interface PagoRepository extends JpaRepository<Pago, UUID> {
  Optional<Pago> findFirstByOrdenIdAndUsuarioIdAndResultado(UUID ordenId, String usuarioId,
      PagoService.Resultado resultado);
  Optional<Pago> findFirstByOrdenIdAndUsuarioIdOrderByOcurrioEnDescIdDesc(UUID ordenId, String usuarioId);
  long countByOrdenIdAndUsuarioIdAndTarjetaNot(UUID ordenId, String usuarioId, PagoService.TarjetaDemo tarjeta);
  long countByTarjetaAndOcurrioEnAfterAndResultadoNot(PagoService.TarjetaDemo tarjeta, Instant desde,
      PagoService.Resultado resultado);
  List<Pago> findTop20ByPublicadoEnIsNullAndResultadoNotOrderByOcurrioEnAscIdAsc(
      PagoService.Resultado resultado);
  Optional<Pago> findFirstByTokenWebpay(String tokenWebpay);

  long countByUsuarioIdAndTarjetaAndOcurrioEnAfter(String usuarioId, PagoService.TarjetaDemo tarjeta,
      Instant desde);
  Optional<Pago> findFirstByOrdenIdAndUsuarioIdAndTarjetaAndResultadoOrderByOcurrioEnDescIdDesc(
      UUID ordenId, String usuarioId, PagoService.TarjetaDemo tarjeta, PagoService.Resultado resultado);
  Optional<Pago> findFirstByBuyOrderAndUsuarioIdAndTokenWebpayIsNotNullOrderByOcurrioEnDescIdDesc(
      String buyOrder, String usuarioId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select p from Pago p where p.id = :id")
  Optional<Pago> bloquearIntento(UUID id);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select p from Pago p where p.tokenWebpay = :token")
  Optional<Pago> bloquearTokenWebpay(String token);

  List<Pago> findTop20ByFaseAndResultadoAndOcurrioEnBeforeOrderByOcurrioEn(
      String fase, PagoService.Resultado resultado, Instant antes);

  @Query("""
      select p from Pago p where p.tarjeta = :tarjeta and p.resultado = :pendiente
        and p.tokenWebpay is not null and p.ocurrioEn between :desde and :hasta
      order by p.consultaWebpayEn nulls first, p.ocurrioEn, p.id
      """)
  List<Pago> pendientesWebpay(PagoService.TarjetaDemo tarjeta, PagoService.Resultado pendiente,
      Instant desde, Instant hasta, Pageable pagina);

  @Modifying @Transactional
  @Query("update Pago p set p.consultaWebpayEn = :cuando where p.id = :id and p.resultado = :pendiente")
  void marcarConsultaWebpay(UUID id, Instant cuando, PagoService.Resultado pendiente);

  @Modifying @Transactional
  @Query("update Pago p set p.publicadoEn = :cuando where p.id = :id and p.publicadoEn is null")
  void marcarPublicado(UUID id, Instant cuando);
}
