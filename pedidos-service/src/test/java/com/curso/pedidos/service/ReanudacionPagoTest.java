package com.curso.pedidos.service;

import com.curso.pedidos.client.MercadoPagoClient;
import com.curso.pedidos.dto.CrearPedidoRequest;
import com.curso.pedidos.dto.CursoDto;
import com.curso.pedidos.dto.PreferenciaResponse;
import com.curso.pedidos.dto.UsuarioDto;
import com.curso.pedidos.entity.EstadoPedido;
import com.curso.pedidos.entity.Pedido;
import com.curso.pedidos.exception.PagoEnProcesoException;
import com.curso.pedidos.exception.PagoNoVerificableException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Checkout, reanudacion de pago, vencimiento de reservas y webhook en PedidoService. */
class ReanudacionPagoTest {

    private PedidosFakes f;
    private PedidoService service;

    // Comportamiento configurable de Mercado Pago
    private boolean mpCaido;
    private List<Map<String, Object>> pagosMp;
    private Optional<String> urlPreferenciaExistente;
    private boolean crearPreferenciaFalla;
    private final AtomicInteger preferenciasCreadas = new AtomicInteger();
    private final AtomicInteger busquedasPagos = new AtomicInteger();
    private Map<String, Object> pagoConsultado;

    @BeforeEach
    void setUp() {
        f = new PedidosFakes();
        mpCaido = false;
        pagosMp = new ArrayList<>();
        urlPreferenciaExistente = Optional.of("https://mp/checkout?pref_id=PREF-EXISTENTE");
        crearPreferenciaFalla = false;
        MercadoPagoClient mp = new MercadoPagoClient(RestClient.create(), "APP_USR-ficticio", "s", "f", "p") {
            @Override
            public PreferenciaResponse crearPreferencia(Pedido pedido, UsuarioDto e, CursoDto c) {
                if (crearPreferenciaFalla) {
                    return new PreferenciaResponse(null, null);
                }
                int n = preferenciasCreadas.incrementAndGet();
                return new PreferenciaResponse("PREF-NUEVA-" + n, "https://mp/checkout?pref_id=PREF-NUEVA-" + n);
            }

            @Override
            public Optional<String> obtenerUrlCheckout(String preferenceId) {
                return preferenceId == null ? Optional.empty() : urlPreferenciaExistente;
            }

            @Override
            public List<Map<String, Object>> buscarPagosPorReferencia(String externalReference) {
                busquedasPagos.incrementAndGet();
                if (mpCaido) {
                    throw new PagoNoVerificableException("MP no disponible");
                }
                return pagosMp.stream().filter(p -> externalReference.equals(p.get("external_reference"))).toList();
            }

            @Override
            public Map<String, Object> consultarPago(String paymentId) {
                return pagoConsultado;
            }
        };
        service = f.service(mp);
    }

    private CrearPedidoRequest checkout() {
        CrearPedidoRequest r = new CrearPedidoRequest();
        r.setEstudianteId(f.estudianteId);
        r.setCursoId(f.cursoId);
        return r;
    }

    private static LocalDateTime vigente() {
        return LocalDateTime.now().plusMinutes(10);
    }

    private static LocalDateTime vencida() {
        return LocalDateTime.now().minusMinutes(1);
    }

    // =============================================================== checkout nuevo

    @Test
    void sinReservaPreviaCreaPedidoYDescuentaAforoUnaVez() {
        Pedido p = service.crear(checkout());

        assertThat(p.getEstado()).isEqualTo(EstadoPedido.REGISTRADO);
        assertThat(p.getInitPoint()).contains("PREF-NUEVA-1");
        assertThat(p.getMpPreferenceId()).isEqualTo("PREF-NUEVA-1");
        assertThat(f.descuentosAforo).hasValue(1);
        assertThat(f.activos()).isEqualTo(1);
    }

    @Test
    void siFallaLaPreferenciaNoQuedaReservaInutilizable() {
        crearPreferenciaFalla = true;

        assertThatThrownBy(() -> service.crear(checkout())).isInstanceOf(PagoNoVerificableException.class);

        assertThat(f.descuentosAforo).hasValue(1);
        assertThat(f.liberacionesAforo).hasValue(1);   // vacante devuelta
        assertThat(f.activos()).isZero();              // ningun REGISTRADO bloquea el reintento

        crearPreferenciaFalla = false;                 // el reintento funciona de inmediato
        Pedido p = service.crear(checkout());
        assertThat(p.getInitPoint()).isNotNull();
        assertThat(f.activos()).isEqualTo(1);
    }

    // =============================================================== reanudar REGISTRADO vigente

    @Test
    void reservaVigenteSeReanudaConLaPreferenciaExistente() {
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, vigente(), "PREF-EXISTENTE");

        Pedido p = service.crear(checkout());

        assertThat(p.getId()).isEqualTo(previo.getId());
        assertThat(p.getInitPoint()).isEqualTo("https://mp/checkout?pref_id=PREF-EXISTENTE");
        assertThat(f.descuentosAforo).hasValue(0);     // no se descuenta aforo otra vez
        assertThat(preferenciasCreadas).hasValue(0);   // no se crea otra preferencia
        assertThat(f.pedidos).hasSize(1);              // no hay pedido duplicado
    }

    @Test
    void siLaPreferenciaAnteriorNoSirveSeCreaOtraParaElMismoPedido() {
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, vigente(), null);   // la preferencia fallo antes
        urlPreferenciaExistente = Optional.empty();

        Pedido p = service.crear(checkout());

        assertThat(p.getId()).isEqualTo(previo.getId());
        assertThat(p.getMpPreferenceId()).isEqualTo("PREF-NUEVA-1");
        assertThat(p.getInitPoint()).contains("PREF-NUEVA-1");
        assertThat(f.descuentosAforo).hasValue(0);
        assertThat(f.pedidos).hasSize(1);
    }

    @Test
    void siNoSePuedeReanudarLaVacanteSigueReservada() {
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, vigente(), "PREF-X");
        urlPreferenciaExistente = Optional.empty();
        crearPreferenciaFalla = true;

        assertThatThrownBy(() -> service.crear(checkout())).isInstanceOf(PagoNoVerificableException.class)
                .hasMessageContaining("sigue reservada");

        assertThat(previo.getEstado()).isEqualTo(EstadoPedido.REGISTRADO);
        assertThat(f.descuentosAforo).hasValue(0);
        assertThat(f.liberacionesAforo).hasValue(0);
    }

    @Test
    void siMercadoPagoNoRespondeUnaReservaRegistradaIgualSeReanuda() {
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, vigente(), "PREF-EXISTENTE");
        mpCaido = true;

        Pedido p = service.crear(checkout());

        assertThat(p.getId()).isEqualTo(previo.getId());
        assertThat(p.getInitPoint()).isNotNull();
        assertThat(f.descuentosAforo).hasValue(0);
    }

    @Test
    void reservaVencidaSinPagoSeLiberaYSeCreaUnaNueva() {
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, vencida(), "PREF-VIEJA");

        Pedido p = service.crear(checkout());

        assertThat(previo.getEstado()).isEqualTo(EstadoPedido.CANCELADO);
        assertThat(p.getId()).isNotEqualTo(previo.getId());
        assertThat(f.liberacionesAforo).hasValue(1);
        assertThat(f.descuentosAforo).hasValue(1);     // neto: una sola vacante ocupada
        assertThat(f.activos()).isEqualTo(1);
    }

    // =============================================================== pedidos pagados (bloqueo)

    @Test
    void pedidoPagadoOConfirmadoSigueBloqueandoElCheckout() {
        for (EstadoPedido estado : List.of(EstadoPedido.PAGADO, EstadoPedido.CONFIRMADO)) {
            setUp();
            f.pedido(estado, null, "PREF");
            assertThatThrownBy(() -> service.crear(checkout()))
                    .isInstanceOf(IllegalStateException.class)
                    .isNotInstanceOf(PagoEnProcesoException.class)
                    .hasMessageContaining("Ya estas matriculado");
            assertThat(f.descuentosAforo).hasValue(0);
            assertThat(preferenciasCreadas).hasValue(0);
            assertThat(busquedasPagos).hasValue(0);
        }
    }

    @Test
    void siMercadoPagoYaAproboElPagoSeAplicaEnVezDeCobrarOtraVez() {
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, vigente(), "PREF-EXISTENTE");
        pagosMp.add(PedidosFakes.pago(777L, "approved", previo, "1.50"));

        Pedido p = service.crear(checkout());

        assertThat(p.getId()).isEqualTo(previo.getId());
        assertThat(p.getEstado()).isEqualTo(EstadoPedido.PAGADO);
        assertThat(p.getMpPaymentId()).isEqualTo("777");
        assertThat(preferenciasCreadas).hasValue(0);
        assertThat(f.comprobantesEmitidos).hasValue(1);
        assertThat(f.descuentosAforo).hasValue(0);
    }

    @Test
    void unFalloDelComprobanteNoRevierteElPagoAprobado() {
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, vigente(), "PREF-EXISTENTE");
        pagoConsultado = PedidosFakes.pago(778L, "approved", previo, "1.50");
        f.comprobanteFalla = true;   // p. ej. comprobantes-service responde 401

        com.curso.pedidos.dto.PagarPedidoRequest req = new com.curso.pedidos.dto.PagarPedidoRequest();
        req.setMpPaymentId("778");
        Pedido p = service.confirmarPagoVerificado(previo.getId(), req);

        assertThat(p.getEstado()).isEqualTo(EstadoPedido.PAGADO);
        assertThat(p.getMpPaymentId()).isEqualTo("778");
        assertThat(f.ultimoComprobante.getEstadoEmail()).isEqualTo("FALLIDO");
    }

    // =============================================================== PENDIENTE_PAGO

    @Test
    void pagoEnProcesoBloqueaUnNuevoCobroYQuedaPendienteDePago() {
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, vigente(), "PREF-EXISTENTE");
        pagosMp.add(PedidosFakes.pago(555L, "in_process", previo, "1.50"));

        assertThatThrownBy(() -> service.crear(checkout())).isInstanceOf(PagoEnProcesoException.class);

        assertThat(previo.getEstado()).isEqualTo(EstadoPedido.PENDIENTE_PAGO);
        assertThat(preferenciasCreadas).hasValue(0);
        assertThat(f.descuentosAforo).hasValue(0);
    }

    @Test
    void pendienteDePagoConPagoRechazadoPermiteReintentarElMismoPedido() {
        Pedido previo = f.pedido(EstadoPedido.PENDIENTE_PAGO, vigente(), "PREF-EXISTENTE");
        pagosMp.add(PedidosFakes.pago(556L, "rejected", previo, "1.50"));

        Pedido p = service.crear(checkout());

        assertThat(p.getId()).isEqualTo(previo.getId());
        assertThat(p.getEstado()).isEqualTo(EstadoPedido.REGISTRADO);
        assertThat(p.getInitPoint()).isNotNull();
        assertThat(f.descuentosAforo).hasValue(0);
    }

    @Test
    void pendienteDePagoSinPoderVerificarNoPermiteCobrarDeNuevo() {
        Pedido previo = f.pedido(EstadoPedido.PENDIENTE_PAGO, vigente(), "PREF-EXISTENTE");
        mpCaido = true;

        assertThatThrownBy(() -> service.crear(checkout())).isInstanceOf(PagoNoVerificableException.class);

        assertThat(previo.getEstado()).isEqualTo(EstadoPedido.PENDIENTE_PAGO);
        assertThat(preferenciasCreadas).hasValue(0);
        assertThat(f.descuentosAforo).hasValue(0);
    }

    @Test
    void webhookConPagoPendienteMarcaElPedidoPendienteDePago() {
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, vigente(), "PREF-EXISTENTE");
        pagoConsultado = PedidosFakes.pago(321L, "pending", previo, "1.50");

        assertThat(service.procesarPagoMercadoPago("321")).isNull();
        assertThat(previo.getEstado()).isEqualTo(EstadoPedido.PENDIENTE_PAGO);
    }

    // =============================================================== vencimiento de reservas

    @Test
    void reservaVencidaSinPagoSeCancelaYLiberaLaVacante() {
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, vencida(), "PREF");

        assertThat(service.expirarReserva(previo.getId())).isEqualTo(PedidoService.ResultadoExpiracion.CANCELADA);
        assertThat(previo.getEstado()).isEqualTo(EstadoPedido.CANCELADO);
        assertThat(f.liberacionesAforo).hasValue(1);
    }

    @Test
    void reservaVencidaConPagoAprobadoSeConfirmaEnVezDeCancelar() {
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, vencida(), "PREF");
        pagosMp.add(PedidosFakes.pago(888L, "approved", previo, "1.50"));

        assertThat(service.expirarReserva(previo.getId())).isEqualTo(PedidoService.ResultadoExpiracion.PAGO_APLICADO);
        assertThat(previo.getEstado()).isEqualTo(EstadoPedido.PAGADO);
        assertThat(f.liberacionesAforo).hasValue(0);
    }

    @Test
    void reservaVencidaConPagoEnProcesoSeExtiendeSinLiberar() {
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, vencida(), "PREF");
        pagosMp.add(PedidosFakes.pago(889L, "in_process", previo, "1.50"));

        assertThat(service.expirarReserva(previo.getId()))
                .isEqualTo(PedidoService.ResultadoExpiracion.EXTENDIDA_PAGO_EN_PROCESO);
        assertThat(previo.getEstado()).isEqualTo(EstadoPedido.PENDIENTE_PAGO);
        assertThat(previo.getReservaExpiraEn()).isAfter(LocalDateTime.now());
        assertThat(f.liberacionesAforo).hasValue(0);
    }

    @Test
    void pagoEnProcesoPorMasDelLimiteTerminaCancelandose() {
        Pedido previo = f.pedido(EstadoPedido.PENDIENTE_PAGO, vencida(), "PREF");
        previo.setFechaRegistro(LocalDateTime.now().minusHours(PedidoService.HORAS_MAXIMAS_PAGO_EN_PROCESO + 1));
        pagosMp.add(PedidosFakes.pago(890L, "pending", previo, "1.50"));

        assertThat(service.expirarReserva(previo.getId())).isEqualTo(PedidoService.ResultadoExpiracion.CANCELADA);
        assertThat(f.liberacionesAforo).hasValue(1);
    }

    @Test
    void siMercadoPagoNoRespondeNoSeCancelaACiegas() {
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, vencida(), "PREF");
        mpCaido = true;

        assertThat(service.expirarReserva(previo.getId())).isEqualTo(PedidoService.ResultadoExpiracion.REINTENTAR);
        assertThat(previo.getEstado()).isEqualTo(EstadoPedido.REGISTRADO);
        assertThat(f.liberacionesAforo).hasValue(0);
    }

    @Test
    void reservaAunVigenteNoSeToca() {
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, vigente(), "PREF");
        assertThat(service.expirarReserva(previo.getId())).isEqualTo(PedidoService.ResultadoExpiracion.OMITIDA);
        assertThat(busquedasPagos).hasValue(0);
    }

    @Test
    void laTareaProgramadaSigueConLasDemasSiUnaFalla() {
        Pedido a = f.pedido(EstadoPedido.REGISTRADO, vencida(), "PREF-A");
        Pedido b = f.pedido(EstadoPedido.REGISTRADO, vencida(), "PREF-B");
        pagosMp.add(PedidosFakes.pago(900L, "approved", b, "1.50"));
        f.liberarAforoFalla = true;     // cancelar 'a' falla

        service.expirarReservasVencidas();

        assertThat(b.getEstado()).isEqualTo(EstadoPedido.PAGADO);
    }

    // =============================================================== cancelacion manual

    @Test
    void noSeCancelaUnPedidoConPagoAprobadoOEnProceso() {
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, vigente(), "PREF");
        pagosMp.add(PedidosFakes.pago(901L, "approved", previo, "1.50"));
        assertThatThrownBy(() -> service.cancelar(previo.getId())).isInstanceOf(IllegalStateException.class);

        pagosMp.clear();
        pagosMp.add(PedidosFakes.pago(902L, "in_process", previo, "1.50"));
        assertThatThrownBy(() -> service.cancelar(previo.getId())).isInstanceOf(PagoEnProcesoException.class);

        assertThat(previo.getEstado()).isEqualTo(EstadoPedido.REGISTRADO);
        assertThat(f.liberacionesAforo).hasValue(0);
    }

    @Test
    void cancelacionManualSinPagoLiberaLaVacante() {
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, vigente(), "PREF");
        service.cancelar(previo.getId());
        assertThat(previo.getEstado()).isEqualTo(EstadoPedido.CANCELADO);
        assertThat(f.liberacionesAforo).hasValue(1);
    }
}
