package com.curso.pedidos.client;

import com.curso.pedidos.dto.CursoDto;
import com.curso.pedidos.dto.PreferenciaResponse;
import com.curso.pedidos.dto.UsuarioDto;
import com.curso.pedidos.entity.Pedido;
import com.curso.pedidos.exception.PagoNoVerificableException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.ExpectedCount.never;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

/**
 * Contrato HTTP de MercadoPagoClient para checkout: seleccion de init_point / sandbox_init_point,
 * recuperacion de preferencias, busqueda de pagos por external_reference y logs de error.
 */
class MercadoPagoCheckoutTest {

    private static final String PREF_JSON = """
            {"id":"PREF-1","init_point":"https://www.mercadopago.com.pe/checkout/v1/redirect?pref_id=PREF-1",
             "sandbox_init_point":"https://sandbox.mercadopago.com.pe/checkout/v1/redirect?pref_id=PREF-1"}""";
    private static final String PROD_URL = "https://www.mercadopago.com.pe/checkout/v1/redirect?pref_id=PREF-1";
    private static final String SANDBOX_URL = "https://sandbox.mercadopago.com.pe/checkout/v1/redirect?pref_id=PREF-1";

    private MockRestServiceServer server;

    private MercadoPagoClient client(String token, String modo) {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://mp.invalid");
        server = MockRestServiceServer.bindTo(builder).build();
        MercadoPagoClient mp = new MercadoPagoClient(builder.build(), token, "s", "f", "p");
        mp.setModoCheckout(modo);
        return mp;
    }

    private static Pedido pedido() {
        Pedido p = new Pedido();
        p.setId(UUID.fromString("11111111-2222-3333-4444-555555555555"));
        p.setCursoId(UUID.randomUUID());
        p.setMonto(new BigDecimal("1.50"));
        p.setReservaExpiraEn(LocalDateTime.now().plusMinutes(15));
        return p;
    }

    private PreferenciaResponse crear(MercadoPagoClient mp) {
        UsuarioDto u = new UsuarioDto();
        u.setNombres("Ana");
        u.setCorreo("ana@example.invalid");
        CursoDto c = new CursoDto();
        c.setTitulo("Curso");
        return mp.crearPreferencia(pedido(), u, c);
    }

    // ---------------------------------------------------------------- init_point vs sandbox_init_point

    @Test
    void autoConTokenTestUsaSandboxInitPoint() {
        MercadoPagoClient mp = client("TEST-123", "auto");
        server.expect(requestTo("http://mp.invalid/checkout/preferences")).andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess(PREF_JSON, MediaType.APPLICATION_JSON));
        assertThat(crear(mp).getInitPoint()).isEqualTo(SANDBOX_URL);
        assertThat(mp.usaSandbox()).isTrue();
    }

    @Test
    void autoConTokenDeProduccionUsaInitPoint() {
        // Credenciales de produccion de un VENDEDOR DE PRUEBA: el flujo recomendado por Mercado Pago.
        MercadoPagoClient mp = client("APP_USR-123", "auto");
        server.expect(requestTo("http://mp.invalid/checkout/preferences"))
                .andRespond(withSuccess(PREF_JSON, MediaType.APPLICATION_JSON));
        assertThat(crear(mp).getInitPoint()).isEqualTo(PROD_URL);
        assertThat(mp.usaSandbox()).isFalse();
    }

    @Test
    void modoForzadoTienePrioridadSobreElToken() {
        assertThat(client("TEST-123", "produccion").usaSandbox()).isFalse();
        assertThat(client("APP_USR-123", "sandbox").usaSandbox()).isTrue();
        assertThat(client("APP_USR-123", "valor-invalido").usaSandbox()).isFalse(); // AUTO
    }

    @Test
    void siFaltaLaUrlPreferidaSeUsaLaOtra() {
        MercadoPagoClient mp = client("TEST-123", "auto");
        assertThat(mp.seleccionarUrlCheckout(Map.of("id", "P", "init_point", PROD_URL))).isEqualTo(PROD_URL);
        assertThat(mp.seleccionarUrlCheckout(Map.of("id", "P"))).isNull();
    }

    // ---------------------------------------------------------------- creacion de preferencia

    @Test
    void laPreferenciaReferenciaAlPedidoYVenceConLaReserva() {
        MercadoPagoClient mp = client("APP_USR-123", "auto");
        server.expect(requestTo("http://mp.invalid/checkout/preferences"))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer APP_USR-123"))
                .andExpect(jsonPath("$.external_reference").value("11111111-2222-3333-4444-555555555555"))
                .andExpect(jsonPath("$.expires").value(true))
                .andExpect(jsonPath("$.expiration_date_to").isNotEmpty())
                .andExpect(jsonPath("$.items[0].currency_id").value("PEN"))
                .andRespond(withSuccess(PREF_JSON, MediaType.APPLICATION_JSON));
        PreferenciaResponse r = crear(mp);
        assertThat(r.getId()).isEqualTo("PREF-1");
        server.verify();
    }

    @Test
    void errorDelProveedorAlCrearPreferenciaNoDevuelveUrl() {
        MercadoPagoClient mp = client("APP_USR-123", "auto");
        server.expect(requestTo("http://mp.invalid/checkout/preferences"))
                .andRespond(withBadRequest().contentType(MediaType.APPLICATION_JSON)
                        .body("{\"message\":\"invalid unit_price\",\"error\":\"bad_request\",\"status\":400}"));
        PreferenciaResponse r = crear(mp);
        assertThat(r.getId()).isNull();
        assertThat(r.getInitPoint()).isNull();
    }

    @Test
    void sinCredencialesNoSeLlamaAlProveedor() {
        MercadoPagoClient mp = client("", "auto");
        server.expect(never(), requestTo("http://mp.invalid/checkout/preferences"));
        assertThat(crear(mp).getInitPoint()).isNull();
        assertThat(mp.obtenerUrlCheckout("PREF-1")).isEmpty();
        assertThat(mp.buscarPagosPorReferencia("x")).isEmpty();
        server.verify();
    }

    // ---------------------------------------------------------------- recuperar preferencia existente

    @Test
    void recuperaLaUrlDeUnaPreferenciaExistente() {
        MercadoPagoClient mp = client("APP_USR-123", "auto");
        server.expect(requestTo("http://mp.invalid/checkout/preferences/PREF-1")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(PREF_JSON, MediaType.APPLICATION_JSON));
        assertThat(mp.obtenerUrlCheckout("PREF-1")).contains(PROD_URL);
        server.verify();
    }

    @Test
    void preferenciaVencidaOInexistenteNoDevuelveUrl() {
        MercadoPagoClient mp = client("APP_USR-123", "auto");
        server.expect(requestTo("http://mp.invalid/checkout/preferences/PREF-1"))
                .andRespond(withSuccess("""
                        {"id":"PREF-1","init_point":"https://x","expires":true,
                         "expiration_date_to":"2020-01-01T00:00:00.000-05:00"}""", MediaType.APPLICATION_JSON));
        assertThat(mp.obtenerUrlCheckout("PREF-1")).isEmpty();

        MercadoPagoClient mp2 = client("APP_USR-123", "auto");
        server.expect(requestTo("http://mp.invalid/checkout/preferences/PREF-2")).andRespond(withStatus(HttpStatus.NOT_FOUND));
        assertThat(mp2.obtenerUrlCheckout("PREF-2")).isEmpty();
    }

    @Test
    void identificadorDePreferenciaInvalidoNoSeConsulta() {
        MercadoPagoClient mp = client("APP_USR-123", "auto");
        assertThat(mp.obtenerUrlCheckout("../payments")).isEmpty();
        assertThat(mp.obtenerUrlCheckout(null)).isEmpty();
        server.verify();
    }

    // ---------------------------------------------------------------- pagos por external_reference

    @Test
    void buscaPagosPorReferenciaDelPedido() {
        MercadoPagoClient mp = client("APP_USR-123", "auto");
        server.expect(requestTo("http://mp.invalid/v1/payments/search?external_reference=ped-1&sort=date_created&criteria=desc"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("{\"results\":[{\"id\":9,\"status\":\"rejected\"},{\"id\":8,\"status\":\"approved\"}]}",
                        MediaType.APPLICATION_JSON));
        List<Map<String, Object>> pagos = mp.buscarPagosPorReferencia("ped-1");
        assertThat(pagos).hasSize(2);
        assertThat(pagos.get(1).get("status")).isEqualTo("approved");
        server.verify();
    }

    @Test
    void siElProveedorFallaNoSeAsumeQueNoHuboPago() {
        MercadoPagoClient mp = client("APP_USR-123", "auto");
        server.expect(requestTo("http://mp.invalid/v1/payments/search?external_reference=ped-1&sort=date_created&criteria=desc"))
                .andRespond(withServerError());
        assertThatThrownBy(() -> mp.buscarPagosPorReferencia("ped-1")).isInstanceOf(PagoNoVerificableException.class);
    }

    // ---------------------------------------------------------------- logs

    @Test
    void elDetalleDelErrorIncluyeLaRespuestaDeMercadoPagoSinElToken() {
        HttpClientErrorException ex = HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "Bad Request", HttpHeaders.EMPTY,
                "{\"message\":\"Una de las partes es de prueba\",\n \"cause\":[{\"code\":\"2034\"}]}".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8);
        String d = MercadoPagoClient.detalle(ex);
        assertThat(d).startsWith("HTTP 400").contains("Una de las partes es de prueba").contains("2034").doesNotContain("\n");

        String d2 = MercadoPagoClient.detalle(new IllegalStateException("fallo con Bearer APP_USR-secreto"));
        assertThat(d2).doesNotContain("APP_USR-secreto").contains("Bearer ***");
    }
}
