package com.curso.pedidos.service;

import com.curso.pedidos.entity.Notificacion;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class WhatsAppServicioLocalTest {

    private HttpServer server;
    private final AtomicReference<String> cuerpo = new AtomicReference<>();
    private final AtomicReference<String> clave = new AtomicReference<>();

    private String iniciar(int status, String respuesta) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/whatsapp/send", ex -> {
            cuerpo.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            clave.set(ex.getRequestHeaders().getFirst("X-Internal-Key"));
            byte[] out = respuesta.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, out.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(out); }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void detener() {
        if (server != null) server.stop(0);
    }

    private WhatsAppCloudService servicio(String url) {
        WhatsAppCloudService s = new WhatsAppCloudService(true, "http://meta.invalid", "v21.0", "", "", "");
        s.configurarServicioLocal(url, "clave-interna");
        return s;
    }

    @Test
    void sinMetaUsaWhatsappServiceConLaClaveInterna() throws IOException {
        WhatsAppCloudService s = servicio(iniciar(200, "{\"success\":true}"));
        Notificacion n = new Notificacion();

        assertThat(s.usaServicioLocal()).isTrue();
        assertThat(s.enviarMensajeTexto("935 300 159", "Hola", n)).isTrue();
        assertThat(n.getEstado()).isEqualTo("ENVIADO");
        assertThat(cuerpo.get()).contains("\"phone\":\"51935300159\"").contains("\"message\":\"Hola\"");
        assertThat(clave.get()).isEqualTo("clave-interna");
    }

    @Test
    void sinTelefonoVinculadoQuedaFallidoConPista() throws IOException {
        WhatsAppCloudService s = servicio(iniciar(503, "{\"success\":false}"));
        Notificacion n = new Notificacion();

        assertThat(s.enviarMensajeTexto("935300159", "Hola", n)).isFalse();
        assertThat(n.getEstado()).isEqualTo("FALLIDO");
        assertThat(n.getUltimoError()).contains("503").contains("QR");
    }

    @Test
    void servicioCaidoQuedaFallidoSinLanzar() {
        WhatsAppCloudService s = servicio("http://127.0.0.1:1");
        Notificacion n = new Notificacion();

        assertThat(s.enviarMensajeTexto("935300159", "Hola", n)).isFalse();
        assertThat(n.getEstado()).isEqualTo("FALLIDO");
    }

    @Test
    void conMetaConfiguradaNoUsaElServicioLocal() {
        WhatsAppCloudService s = new WhatsAppCloudService(true, "http://meta.invalid", "v21.0", "123", "token", "");
        s.configurarServicioLocal("http://127.0.0.1:1", "clave");
        assertThat(s.usaServicioLocal()).isFalse();
    }

    @Test
    void sinUrlNoHayServicioLocal() {
        WhatsAppCloudService s = new WhatsAppCloudService(true, "http://meta.invalid", "v21.0", "", "", "");
        s.configurarServicioLocal("", "clave");
        assertThat(s.usaServicioLocal()).isFalse();
    }
}
