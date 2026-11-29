package com.curso.pedidos.service;

import com.curso.pedidos.client.MercadoPagoClient;
import com.curso.pedidos.dto.CrearPedidoRequest;
import com.curso.pedidos.entity.EstadoPedido;
import com.curso.pedidos.entity.Pedido;
import com.curso.pedidos.exception.PagoEnProcesoException;
import com.curso.pedidos.exception.PagoNoVerificableException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.ExpectedCount.never;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

/**
 * Integracion PedidoService + MercadoPagoClient real sobre HTTP simulado (MockRestServiceServer):
 * verifica las llamadas exactas a la API de Mercado Pago en cada escenario del checkout.
 */
class PagoMercadoPagoIntegracionTest {

    private PedidosFakes f;
    private MockRestServiceServer mp;

    private PedidoService service(String token) {
        f = new PedidosFakes();
        RestClient.Builder builder = RestClient.builder().baseUrl("http://mp.invalid");
        mp = MockRestServiceServer.bindTo(builder).build();
        MercadoPagoClient client = new MercadoPagoClient(builder.build(), token, "https://web/checkout",
                "https://web/checkout", "https://web/checkout");
        client.setModoCheckout("auto");
        return f.service(client);
    }

    private CrearPedidoRequest checkout() {
        CrearPedidoRequest r = new CrearPedidoRequest();
        r.setEstudianteId(f.estudianteId);
        r.setCursoId(f.cursoId);
        return r;
    }

    private String busqueda(Pedido p) {
        return "http://mp.invalid/v1/payments/search?external_reference=" + p.getId() + "&sort=date_created&criteria=desc";
    }

    @Test
    void reanudaConLaUrlSandboxDeLaPreferenciaExistenteSinCrearOtra() {
        PedidoService service = service("TEST-123");
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, LocalDateTime.now().plusMinutes(10), "PREF-1");

        mp.expect(requestTo(busqueda(previo))).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"results\":[]}", MediaType.APPLICATION_JSON));
        mp.expect(requestTo("http://mp.invalid/checkout/preferences/PREF-1")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"id":"PREF-1","init_point":"https://www.mp/redirect?pref_id=PREF-1",
                         "sandbox_init_point":"https://sandbox.mp/redirect?pref_id=PREF-1"}""", MediaType.APPLICATION_JSON));
        mp.expect(never(), requestTo("http://mp.invalid/checkout/preferences"));

        Pedido p = service.crear(checkout());

        assertThat(p.getId()).isEqualTo(previo.getId());
        assertThat(p.getInitPoint()).isEqualTo("https://sandbox.mp/redirect?pref_id=PREF-1");
        assertThat(f.descuentosAforo).hasValue(0);
        mp.verify();
    }

    @Test
    void checkoutNuevoConRespuesta400DeMercadoPagoLiberaLaVacante() {
        PedidoService service = service("APP_USR-123");
        mp.expect(requestTo("http://mp.invalid/checkout/preferences")).andExpect(method(HttpMethod.POST))
                .andRespond(withBadRequest().contentType(MediaType.APPLICATION_JSON)
                        .body("{\"message\":\"invalid access token\",\"status\":400}"));

        assertThatThrownBy(() -> service.crear(checkout())).isInstanceOf(PagoNoVerificableException.class);

        assertThat(f.descuentosAforo).hasValue(1);
        assertThat(f.liberacionesAforo).hasValue(1);
        assertThat(f.activos()).isZero();
        mp.verify();
    }

    @Test
    void pagoEnProcesoInformadoPorLaApiImpideUnSegundoCobro() {
        PedidoService service = service("APP_USR-123");
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, LocalDateTime.now().plusMinutes(10), "PREF-1");
        mp.expect(requestTo(busqueda(previo))).andRespond(withSuccess(
                "{\"results\":[{\"id\":1,\"status\":\"in_process\",\"external_reference\":\"" + previo.getId() + "\"}]}",
                MediaType.APPLICATION_JSON));
        mp.expect(never(), requestTo("http://mp.invalid/checkout/preferences"));

        assertThatThrownBy(() -> service.crear(checkout())).isInstanceOf(PagoEnProcesoException.class);
        assertThat(previo.getEstado()).isEqualTo(EstadoPedido.PENDIENTE_PAGO);
        mp.verify();
    }

    @Test
    void vencimientoConsultaLaApiYConfirmaUnPagoAprobadoTardio() {
        PedidoService service = service("APP_USR-123");
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, LocalDateTime.now().minusMinutes(2), "PREF-1");
        mp.expect(requestTo(busqueda(previo))).andRespond(withSuccess(
                "{\"results\":[{\"id\":4242,\"status\":\"approved\",\"external_reference\":\"" + previo.getId()
                        + "\",\"currency_id\":\"PEN\",\"transaction_amount\":1.5}]}",
                MediaType.APPLICATION_JSON));

        service.expirarReservasVencidas();

        assertThat(previo.getEstado()).isEqualTo(EstadoPedido.PAGADO);
        assertThat(previo.getMpPaymentId()).isEqualTo("4242");
        assertThat(f.liberacionesAforo).hasValue(0);
        mp.verify();
    }

    @Test
    void vencimientoConApiCaidaNoCancelaNiLibera() {
        PedidoService service = service("APP_USR-123");
        Pedido previo = f.pedido(EstadoPedido.REGISTRADO, LocalDateTime.now().minusMinutes(2), "PREF-1");
        mp.expect(requestTo(busqueda(previo))).andRespond(withServerError());

        service.expirarReservasVencidas();

        assertThat(previo.getEstado()).isEqualTo(EstadoPedido.REGISTRADO);
        assertThat(f.liberacionesAforo).hasValue(0);
        mp.verify();
    }
}
