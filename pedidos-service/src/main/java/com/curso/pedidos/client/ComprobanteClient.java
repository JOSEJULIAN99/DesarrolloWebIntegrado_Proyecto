package com.curso.pedidos.client;

import com.curso.pedidos.dto.CursoDto;
import com.curso.pedidos.dto.UsuarioDto;
import com.curso.pedidos.entity.Pedido;
import com.curso.pedidos.entity.TipoComprobante;
import com.curso.pedidos.exception.RemoteServiceException;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.HashMap;
import java.util.Map;

@Component
public class ComprobanteClient {

    private static final Logger log = LoggerFactory.getLogger(ComprobanteClient.class);
    private final RestClient restClient;

    public ComprobanteClient(String comprobantesUrl) {
        this(comprobantesUrl, "");
    }

    public ComprobanteClient(String comprobantesUrl, String internalKey) {
        this(comprobantesUrl, internalKey, 10000, 45000);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ComprobanteClient(@Value("${services.comprobantes.url:${COMPROBANTES_SERVICE_URL:http://127.0.0.1:8084}}") String comprobantesUrl,
                             @Value("${security.internal-key:${INTERNAL_API_KEY:}}") String internalKey,
                             @Value("${http.client.connect-timeout-ms:${HTTP_CLIENT_CONNECT_TIMEOUT_MS:10000}}") int connectTimeoutMs,
                             @Value("${http.client.read-timeout-ms:${HTTP_CLIENT_READ_TIMEOUT_MS:45000}}") int readTimeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeoutMs);
        factory.setReadTimeout(readTimeoutMs);
        RestClient.Builder builder = RestClient.builder().requestFactory(factory).baseUrl(comprobantesUrl);
        // comprobantes-service (Python) no valida JWT: exige la clave interna entre servicios.
        if (internalKey != null && !internalKey.isBlank()) {
            builder.defaultHeader("X-Internal-Key", internalKey);
        }
        this.restClient = builder.build();
    }

    ComprobanteClient(RestClient client) {
        this.restClient = client;
    }

    /** PDF del comprobante ya emitido (o null si todavia no existe). */
    public byte[] descargarComprobante(java.util.UUID pedidoId) {
        try {
            return restClient.get().uri("/api/comprobantes/{id}/descargar", pedidoId)
                    .retrieve()
                    .body(byte[].class);
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound ex) {
            return null;
        } catch (Exception ex) {
            throw new IllegalStateException("No se pudo obtener el comprobante en este momento.");
        }
    }

    /** Pide a comprobantes-service el PDF del certificado (endpoint interno). */
    public byte[] generarCertificado(Map<String, Object> datos) {
        try {
            return restClient.post().uri("/api/comprobantes/certificado")
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .body(datos)
                    .retrieve()
                    .body(byte[].class);
        } catch (Exception ex) {
            throw new IllegalStateException("No se pudo generar el certificado en este momento.");
        }
    }

    public void emitirYEnviarComprobante(Pedido pedido,
                                          UsuarioDto estudiante,
                                          CursoDto curso,
                                          TipoComprobante tipoComprobante,
                                          String rucCliente,
                                          String razonSocial) {
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("pedidoId", pedido.getId().toString());
            body.put("codigoOrden", pedido.getCodigoOrden());
            body.put("estudiante", (estudiante.getNombres() + " " + (estudiante.getApellidos() == null ? "" : estudiante.getApellidos())).trim());
            body.put("correo", estudiante.getCorreo());
            body.put("curso", curso.getTitulo());
            body.put("monto", pedido.getMonto());
            body.put("tipoComprobante", tipoComprobante != null ? tipoComprobante.name() : "BOLETA");
            body.put("horario", curso.getHorario());
            body.put("modalidad", curso.getModalidad());
            body.put("enlaceClase", curso.getEnlaceClase());
            body.put("direccionClase", curso.getDireccionClase());
            body.put("aula", curso.getAula());

            if (tipoComprobante == TipoComprobante.FACTURA) {
                body.put("rucCliente", rucCliente);
                body.put("razonSocial", razonSocial);
            }

            Map<?, ?> response = restClient.post()
                    .uri("/api/comprobantes/enviar")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(Map.class);
            if (response == null || !Boolean.TRUE.equals(response.get("success")) || !"ENVIADO".equals(response.get("estado"))) {
                throw new IllegalStateException("Envio no confirmado");
            }

            log.info("[COMPROBANTE CLIENT] PDF y correo despachados exitosamente por comprobantes-service para orden {}", pedido.getCodigoOrden());
        } catch (Exception ex) {
            // Causa real en el log (p. ej. 401 por X-Internal-Key distinta, 5xx, timeout); el mensaje al cliente no cambia.
            log.error("[COMPROBANTE CLIENT] Fallo al emitir/enviar el comprobante de la orden {}: {}",
                    pedido.getCodigoOrden(), detalle(ex));
            throw new RemoteServiceException("No se pudo confirmar el envio del comprobante. Consulte su estado antes de reintentar.");
        }
    }

    static String detalle(Exception ex) {
        if (ex instanceof org.springframework.web.client.RestClientResponseException r) {
            String cuerpo = r.getResponseBodyAsString();
            cuerpo = cuerpo == null ? "" : cuerpo.replaceAll("\\s+", " ").trim();
            return "HTTP " + r.getStatusCode().value() + " " + (cuerpo.length() > 300 ? cuerpo.substring(0, 300) + "..." : cuerpo)
                    + (r.getStatusCode().value() == 401 ? " (revisar que INTERNAL_API_KEY sea igual en pedidos y comprobantes)" : "");
        }
        return ex.getClass().getSimpleName() + (ex.getMessage() != null ? ": " + ex.getMessage() : "");
    }
}
