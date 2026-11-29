package com.curso.pedidos.client;

import com.curso.pedidos.dto.CursoDto;
import com.curso.pedidos.dto.PreferenciaResponse;
import com.curso.pedidos.dto.UsuarioDto;
import com.curso.pedidos.entity.Pedido;
import com.curso.pedidos.exception.PagoNoVerificableException;
import com.curso.pedidos.exception.PagoRechazadoException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

@Component
public class MercadoPagoClient {

    private static final Logger log = LoggerFactory.getLogger(MercadoPagoClient.class);
    private static final Pattern PAYMENT_ID = Pattern.compile("\\d{1,20}");
    private static final Pattern PREFERENCE_ID = Pattern.compile("[A-Za-z0-9-]{1,100}");
    private static final DateTimeFormatter ISO_MP = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX");

    /** Modo de checkout: auto (segun el token), sandbox o produccion. */
    public enum ModoCheckout { AUTO, SANDBOX, PRODUCCION }

    private final RestClient restClient;
    private final String accessToken;
    private final String backUrlSuccess;
    private final String backUrlFailure;
    private final String backUrlPending;
    private String notificationUrl;
    private ModoCheckout modoCheckout = ModoCheckout.AUTO;

    /** URL publica del webhook (via gateway). Si esta vacia, Mercado Pago usa la configurada en su panel. */
    @Autowired(required = false)
    public void setNotificationUrl(@Value("${mercadopago.notification-url:}") String notificationUrl) {
        this.notificationUrl = notificationUrl;
    }

    /**
     * mercadopago.checkout-mode:
     *  - auto (por defecto): token "TEST-..." (credenciales de prueba de una cuenta real) usa
     *    sandbox_init_point; token "APP_USR-..." (produccion, incluido el de un vendedor de prueba) usa init_point.
     *  - sandbox / produccion: fuerza la URL correspondiente.
     */
    @Autowired(required = false)
    public void setModoCheckout(@Value("${mercadopago.checkout-mode:auto}") String modo) {
        this.modoCheckout = parseModo(modo);
    }

    @Autowired
    public MercadoPagoClient(
            @Value("${mercadopago.api-base-url:https://api.mercadopago.com}") String apiBaseUrl,
            @Value("${mercadopago.access-token:}") String accessToken,
            @Value("${mercadopago.back-url.success:http://localhost:4200/checkout}") String backUrlSuccess,
            @Value("${mercadopago.back-url.failure:http://localhost:4200/checkout}") String backUrlFailure,
            @Value("${mercadopago.back-url.pending:http://localhost:4200/checkout}") String backUrlPending
    ) {
        this(RestClient.builder().requestFactory(timeouts()).baseUrl(apiBaseUrl).build(), accessToken, backUrlSuccess, backUrlFailure, backUrlPending);
    }

    public MercadoPagoClient(RestClient restClient, String accessToken,
                             String backUrlSuccess, String backUrlFailure, String backUrlPending) {
        this.restClient = restClient;
        this.accessToken = accessToken;
        this.backUrlSuccess = backUrlSuccess;
        this.backUrlFailure = backUrlFailure;
        this.backUrlPending = backUrlPending;
    }

    private static org.springframework.http.client.SimpleClientHttpRequestFactory timeouts() {
        org.springframework.http.client.SimpleClientHttpRequestFactory f = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        f.setConnectTimeout(5000);
        f.setReadTimeout(20000);
        return f;
    }

    static ModoCheckout parseModo(String modo) {
        if (modo == null || modo.isBlank()) {
            return ModoCheckout.AUTO;
        }
        try {
            return ModoCheckout.valueOf(modo.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            log.warn("[MERCADO PAGO] mercadopago.checkout-mode='{}' no valido; se usa AUTO", modo);
            return ModoCheckout.AUTO;
        }
    }

    public boolean isConfigurado() {
        return accessToken != null && !accessToken.isBlank();
    }

    /** true si el checkout debe abrirse en sandbox_init_point. */
    public boolean usaSandbox() {
        return switch (modoCheckout) {
            case SANDBOX -> true;
            case PRODUCCION -> false;
            case AUTO -> accessToken != null && accessToken.trim().startsWith("TEST-");
        };
    }

    /**
     * Elige la URL de checkout de una preferencia segun el modo. Si la preferida no viene en la
     * respuesta, usa la otra (y lo registra), para no dejar al usuario sin URL de pago.
     */
    String seleccionarUrlCheckout(Map<String, Object> preferencia) {
        String init = texto(preferencia.get("init_point"));
        String sandbox = texto(preferencia.get("sandbox_init_point"));
        String preferida = usaSandbox() ? sandbox : init;
        if (preferida != null) {
            return preferida;
        }
        String alternativa = usaSandbox() ? init : sandbox;
        if (alternativa != null) {
            log.warn("[MERCADO PAGO] La preferencia {} no trae {}; se usa {}", preferencia.get("id"),
                    usaSandbox() ? "sandbox_init_point" : "init_point", usaSandbox() ? "init_point" : "sandbox_init_point");
        }
        return alternativa;
    }

    /**
     * Crea la preferencia ligada al pedido (external_reference = id del pedido).
     * Si el pedido tiene vencimiento de reserva, la preferencia vence a la misma hora: Mercado Pago
     * no acepta pagos de una reserva ya liberada.
     * Si no hay credenciales o el proveedor falla, devuelve id/initPoint null (nunca URLs ficticias).
     */
    public PreferenciaResponse crearPreferencia(Pedido pedido, UsuarioDto estudiante, CursoDto curso) {
        if (!isConfigurado()) {
            log.warn("[MERCADO PAGO] Access Token no configurado: no se crea preferencia para el pedido {}.", pedido.getId());
            return new PreferenciaResponse(null, null);
        }

        try {
            String correoPayer = (estudiante != null && estudiante.getCorreo() != null && !estudiante.getCorreo().isBlank())
                    ? estudiante.getCorreo()
                    : "test_payer_12345@testuser.com";

            String nombrePayer = (estudiante != null && estudiante.getNombres() != null) ? estudiante.getNombres() : "Estudiante";
            String apellidoPayer = (estudiante != null && estudiante.getApellidos() != null) ? estudiante.getApellidos() : "Prueba";
            String tituloCurso = (curso != null && curso.getTitulo() != null) ? curso.getTitulo() : "Curso Plataforma";
            String descCurso = (curso != null && curso.getDescripcion() != null) ? curso.getDescripcion() : tituloCurso;

            Map<String, Object> body = new java.util.HashMap<>(Map.of(
                    "items", List.of(Map.of(
                            "id", pedido.getCursoId().toString(),
                            "title", tituloCurso,
                            "description", descCurso,
                            "quantity", 1,
                            "unit_price", pedido.getMonto(),
                            "currency_id", "PEN"
                    )),
                    "payer", Map.of(
                            "name", nombrePayer,
                            "surname", apellidoPayer,
                            "email", correoPayer
                    ),
                    "back_urls", Map.of(
                            "success", backUrlSuccess,
                            "failure", backUrlFailure,
                            "pending", backUrlPending
                    ),
                    "external_reference", pedido.getId().toString()
            ));
            if (notificationUrl != null && !notificationUrl.isBlank()) {
                body.put("notification_url", notificationUrl);
            }
            if (pedido.getReservaExpiraEn() != null) {
                body.put("expires", true);
                body.put("expiration_date_to", formatoMp(pedido.getReservaExpiraEn()));
            }

            Map<String, Object> response = restClient.post()
                    .uri("/checkout/preferences")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(new ParameterizedTypeReference<Map<String, Object>>() {});

            if (response != null && response.get("id") != null) {
                String id = String.valueOf(response.get("id"));
                String url = seleccionarUrlCheckout(response);
                if (url == null) {
                    log.error("[MERCADO PAGO] La preferencia {} del pedido {} no trae URL de checkout", id, pedido.getId());
                    return new PreferenciaResponse(null, null);
                }
                log.info("[MERCADO PAGO] Preferencia {} creada para el pedido {} (checkout {})",
                        id, pedido.getId(), usaSandbox() ? "sandbox" : "produccion");
                return new PreferenciaResponse(id, url);
            }
            log.error("[MERCADO PAGO] Respuesta sin id al crear preferencia para el pedido {}", pedido.getId());
        } catch (Exception ex) {
            log.error("[MERCADO PAGO] Error al crear preferencia para el pedido {}: {}", pedido.getId(), detalle(ex));
        }
        return new PreferenciaResponse(null, null);
    }

    /**
     * Recupera la URL de checkout de una preferencia ya creada (GET /checkout/preferences/{id}).
     * Vacio si no existe, vencio o el proveedor falla: el llamador decide si crear otra.
     */
    public Optional<String> obtenerUrlCheckout(String preferenceId) {
        if (!isConfigurado() || preferenceId == null || !PREFERENCE_ID.matcher(preferenceId).matches()) {
            return Optional.empty();
        }
        try {
            Map<String, Object> pref = restClient.get()
                    .uri("/checkout/preferences/{id}", preferenceId)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                    .retrieve()
                    .body(new ParameterizedTypeReference<Map<String, Object>>() {});
            if (pref == null) {
                return Optional.empty();
            }
            if (Boolean.TRUE.equals(pref.get("expires")) && vencida(texto(pref.get("expiration_date_to")))) {
                log.info("[MERCADO PAGO] La preferencia {} ya vencio; se creara otra", preferenceId);
                return Optional.empty();
            }
            return Optional.ofNullable(seleccionarUrlCheckout(pref));
        } catch (Exception ex) {
            log.warn("[MERCADO PAGO] No se pudo recuperar la preferencia {}: {}", preferenceId, detalle(ex));
            return Optional.empty();
        }
    }

    /**
     * Pagos asociados a un pedido (GET /v1/payments/search?external_reference=...), mas recientes primero.
     * Sin credenciales no puede existir pago: lista vacia. Si el proveedor falla lanza
     * PagoNoVerificableException: el llamador NO debe asumir que no hubo pago.
     */
    public List<Map<String, Object>> buscarPagosPorReferencia(String externalReference) {
        if (!isConfigurado()) {
            return List.of();
        }
        try {
            Map<String, Object> response = restClient.get()
                    .uri(b -> b.path("/v1/payments/search")
                            .queryParam("external_reference", externalReference)
                            .queryParam("sort", "date_created")
                            .queryParam("criteria", "desc")
                            .build())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                    .retrieve()
                    .body(new ParameterizedTypeReference<Map<String, Object>>() {});
            Object results = response != null ? response.get("results") : null;
            if (!(results instanceof List<?> lista)) {
                throw new PagoNoVerificableException("Respuesta inesperada al buscar pagos en Mercado Pago");
            }
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> pagos = (List<Map<String, Object>>) lista;
            log.info("[MERCADO PAGO] Pagos del pedido {}: {}", externalReference,
                    pagos.stream().map(p -> p.get("id") + "=" + p.get("status")).toList());
            return pagos;
        } catch (PagoNoVerificableException ex) {
            throw ex;
        } catch (Exception ex) {
            log.error("[MERCADO PAGO] Error al buscar pagos del pedido {}: {}", externalReference, detalle(ex));
            throw new PagoNoVerificableException("No se pudo consultar el estado del pago en Mercado Pago");
        }
    }

    /**
     * Consulta oficial GET /v1/payments/{id}. Nunca devuelve null:
     * lanza PagoRechazadoException (id invalido / inexistente) o
     * PagoNoVerificableException (sin credenciales / proveedor no disponible).
     */
    public Map<String, Object> consultarPago(String paymentId) {
        if (paymentId == null || !PAYMENT_ID.matcher(paymentId).matches()) {
            throw new PagoRechazadoException("Identificador de pago de Mercado Pago invalido");
        }
        if (!isConfigurado()) {
            throw new PagoNoVerificableException("Mercado Pago no esta configurado: no es posible verificar el pago");
        }
        try {
            Map<String, Object> response = restClient.get()
                    .uri("/v1/payments/{id}", paymentId)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                    .retrieve()
                    .body(new ParameterizedTypeReference<Map<String, Object>>() {});
            if (response == null) {
                throw new PagoNoVerificableException("Mercado Pago devolvio una respuesta vacia");
            }
            log.info("[MERCADO PAGO] Consulta de pago {}: status={} status_detail={} external_reference={}",
                    paymentId, response.get("status"), response.get("status_detail"), response.get("external_reference"));
            return response;
        } catch (HttpClientErrorException.NotFound ex) {
            log.warn("[MERCADO PAGO] El pago {} no existe: {}", paymentId, detalle(ex));
            throw new PagoRechazadoException("El pago no existe en Mercado Pago");
        } catch (PagoNoVerificableException | PagoRechazadoException ex) {
            throw ex;
        } catch (Exception ex) {
            log.error("[MERCADO PAGO] Error al consultar pago {}: {}", paymentId, detalle(ex));
            throw new PagoNoVerificableException("No se pudo consultar el pago en Mercado Pago");
        }
    }

    /**
     * Descripcion util de un error del proveedor para los logs: codigo HTTP y el cuerpo devuelto por
     * Mercado Pago (message / cause), en una linea y acotado. Nunca incluye el Access Token.
     */
    static String detalle(Exception ex) {
        if (ex instanceof RestClientResponseException r) {
            String cuerpo = r.getResponseBodyAsString();
            cuerpo = cuerpo == null ? "" : cuerpo.replaceAll("\\s+", " ").trim();
            if (cuerpo.length() > 500) {
                cuerpo = cuerpo.substring(0, 500) + "...";
            }
            return "HTTP " + r.getStatusCode().value() + " " + cuerpo;
        }
        String msg = ex.getMessage();
        return ex.getClass().getSimpleName() + (msg != null ? ": " + msg.replaceAll("Bearer\\s+\\S+", "Bearer ***") : "");
    }

    private static String formatoMp(LocalDateTime fecha) {
        return fecha.atZone(ZoneId.systemDefault()).format(ISO_MP);
    }

    private static boolean vencida(String isoConZona) {
        if (isoConZona == null) {
            return false;
        }
        try {
            return java.time.OffsetDateTime.parse(isoConZona).toInstant().isBefore(java.time.Instant.now());
        } catch (Exception ex) {
            return false;
        }
    }

    private static String texto(Object valor) {
        if (valor == null) {
            return null;
        }
        String s = String.valueOf(valor).trim();
        return s.isEmpty() ? null : s;
    }
}
