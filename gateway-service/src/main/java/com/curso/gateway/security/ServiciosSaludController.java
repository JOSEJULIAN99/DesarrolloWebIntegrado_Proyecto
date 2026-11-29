package com.curso.gateway.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Monitor multi-nube de microservicios remotos (solo ADMIN por la regla /api/seguridad/**).
 * Permite detectar de inmediato cual servidor de las 5 nubes esta UP o DOWN sin afectar al resto.
 */
@RestController
@RequestMapping("/api/seguridad/servicios")
public class ServiciosSaludController {

    private final List<Destino> destinos;
    private final RestClient restClient;
    private final ExecutorService executor = Executors.newFixedThreadPool(5);

    private record Destino(String nombre, String urlBase, String rutaSalud, boolean critico) {}

    public ServiciosSaludController(
            @Value("${spring.cloud.gateway.mvc.routes[0].uri:http://127.0.0.1:8081}") String authUrl,
            @Value("${spring.cloud.gateway.mvc.routes[1].uri:http://127.0.0.1:8082}") String cursosUrl,
            @Value("${spring.cloud.gateway.mvc.routes[2].uri:http://127.0.0.1:8083}") String pedidosUrl,
            @Value("${spring.cloud.gateway.mvc.routes[4].uri:http://127.0.0.1:8084}") String comprobantesUrl,
            @Value("${spring.cloud.gateway.mvc.routes[5].uri:http://127.0.0.1:8085}") String whatsappUrl) {
        this.destinos = List.of(
                new Destino("auth-service", limpiar(authUrl), "/actuator/health", true),
                new Destino("cursos-service", limpiar(cursosUrl), "/actuator/health", true),
                new Destino("pedidos-service", limpiar(pedidosUrl), "/actuator/health", true),
                new Destino("comprobantes-service", limpiar(comprobantesUrl), "/health", false),
                new Destino("whatsapp-service", limpiar(whatsappUrl), "/health", false)
        );
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(4000);
        factory.setReadTimeout(6000);
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    @GetMapping
    public Map<String, Object> estadoServicios() {
        List<CompletableFuture<Map<String, Object>>> futuros = destinos.stream()
                .map(d -> CompletableFuture.supplyAsync(() -> consultar(d), executor))
                .toList();

        List<Map<String, Object>> resultados = futuros.stream()
                .map(CompletableFuture::join)
                .toList();

        long operativos = resultados.stream().filter(r -> "UP".equals(r.get("estado"))).count();
        String estadoGlobal = (operativos == resultados.size()) ? "UP" : (operativos > 0 ? "DEGRADED" : "DOWN");

        Map<String, Object> respuesta = new LinkedHashMap<>();
        respuesta.put("timestamp", Instant.now().toString());
        respuesta.put("estadoGlobal", estadoGlobal);
        respuesta.put("operativos", operativos);
        respuesta.put("total", resultados.size());
        respuesta.put("servicios", resultados);
        return respuesta;
    }

    private Map<String, Object> consultar(Destino destino) {
        long inicio = System.currentTimeMillis();
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("servicio", destino.nombre());
        info.put("critico", destino.critico());
        try {
            var entity = restClient.get()
                    .uri(destino.urlBase() + destino.rutaSalud())
                    .retrieve()
                    .toBodilessEntity();
            boolean ok = entity.getStatusCode().is2xxSuccessful();
            info.put("estado", ok ? "UP" : "DOWN");
            info.put("httpStatus", entity.getStatusCode().value());
        } catch (Exception ex) {
            info.put("estado", "DOWN");
            info.put("detalle", "No responde o timeout al consultar salud");
        }
        info.put("latenciaMs", System.currentTimeMillis() - inicio);
        return info;
    }

    private static String limpiar(String url) {
        if (url == null) return "";
        String t = url.trim();
        return t.endsWith("/") ? t.substring(0, t.length() - 1) : t;
    }
}
