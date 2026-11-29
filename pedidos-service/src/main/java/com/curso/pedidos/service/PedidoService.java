package com.curso.pedidos.service;

import com.curso.pedidos.client.AuthClient;
import com.curso.pedidos.client.ComprobanteClient;
import com.curso.pedidos.client.CursoClient;
import com.curso.pedidos.client.MercadoPagoClient;
import com.curso.pedidos.dto.*;
import com.curso.pedidos.exception.PagoEnProcesoException;
import com.curso.pedidos.exception.PagoNoVerificableException;
import com.curso.pedidos.exception.PagoRechazadoException;
import com.curso.pedidos.exception.RemoteServiceException;
import com.curso.pedidos.entity.*;
import com.curso.pedidos.repository.ComprobanteRepository;
import com.curso.pedidos.repository.NotificacionRepository;
import com.curso.pedidos.repository.PedidoRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class PedidoService {

    private static final Logger log = LoggerFactory.getLogger(PedidoService.class);

    private final PedidoRepository pedidoRepository;
    private final ComprobanteRepository comprobanteRepository;
    private final NotificacionRepository notificacionRepository;
    private final AuthClient authClient;
    private final CursoClient cursoClient;
    private final MercadoPagoClient mercadoPagoClient;
    private final ComprobanteClient comprobanteClient;
    private final WhatsAppCloudService whatsAppCloudService;

    public PedidoService(PedidoRepository pedidoRepository,
                         ComprobanteRepository comprobanteRepository,
                         NotificacionRepository notificacionRepository,
                         AuthClient authClient,
                         CursoClient cursoClient,
                         MercadoPagoClient mercadoPagoClient,
                         ComprobanteClient comprobanteClient,
                         WhatsAppCloudService whatsAppCloudService) {
        this.pedidoRepository = pedidoRepository;
        this.comprobanteRepository = comprobanteRepository;
        this.notificacionRepository = notificacionRepository;
        this.authClient = authClient;
        this.cursoClient = cursoClient;
        this.mercadoPagoClient = mercadoPagoClient;
        this.comprobanteClient = comprobanteClient;
        this.whatsAppCloudService = whatsAppCloudService;
    }

    private TransactionTemplate transactionTemplate;

    /** Las tareas programadas no pasan por el proxy de Spring: cada reserva vencida usa su propia transaccion. */
    @Autowired(required = false)
    public void setTransactionManager(PlatformTransactionManager transactionManager) {
        this.transactionTemplate = transactionManager != null ? new TransactionTemplate(transactionManager) : null;
    }

    private String frontendUrl = "http://localhost:4200";

    /** Base del frontend para los enlaces del WhatsApp (por defecto, la URL de retorno de Mercado Pago sin /checkout). */
    @Autowired(required = false)
    public void setFrontendUrl(@Value("${app.frontend-url:${MERCADOPAGO_BACK_URL:http://localhost:4200/checkout}}") String url) {
        if (url == null || url.isBlank()) return;
        String base = url.trim().replaceAll("/+$", "");
        if (base.endsWith("/checkout")) base = base.substring(0, base.length() - "/checkout".length());
        this.frontendUrl = base;
    }

    public WhatsAppCloudService getWhatsAppCloudService() {
        return whatsAppCloudService;
    }

    /**
     * Checkout. Si el estudiante ya tiene una reserva vigente del curso se REANUDA (misma orden,
     * misma vacante, URL de la preferencia existente) en vez de bloquear el reintento.
     * La proteccion contra matriculas duplicadas se mantiene: nunca hay dos pedidos activos del
     * mismo curso para el mismo estudiante, y un pedido PAGADO/CONFIRMADO bloquea el checkout.
     *
     * noRollbackFor: si Mercado Pago informa un pago en proceso se guarda PENDIENTE_PAGO y se
     * responde 409; ese cambio de estado debe persistir.
     */
    @Transactional(noRollbackFor = PagoEnProcesoException.class)
    public Pedido crear(CrearPedidoRequest request) {
        // 1. Validar existencia del estudiante en auth-service
        UsuarioDto estudiante = authClient.obtenerUsuario(request.getEstudianteId());

        // 1b. Pedidos previos del mismo curso (no cancelados), mas recientes primero
        List<Pedido> previos = pedidoRepository.findByEstudianteId(estudiante.getId()).stream()
                .filter(p -> p.getCursoId().equals(request.getCursoId()) && p.getEstado() != EstadoPedido.CANCELADO)
                .sorted(Comparator.comparing(Pedido::getFechaRegistro,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
        if (previos.stream().anyMatch(PedidoService::estaPagado)) {
            throw new IllegalStateException("Ya estas matriculado en este curso. Revisalo en Mis cursos.");
        }
        for (Pedido previo : previos) {
            Pedido reanudado = reanudarReserva(previo.getId(), estudiante);
            if (reanudado != null) {
                return reanudado;
            }
        }

        // 2. Validar curso y reservar vacante vía HTTP en cursos-service
        CursoDto cursoActualizado = cursoClient.descontarAforo(request.getCursoId());

        // 3. Crear orden de pedido / matrícula
        Pedido pedido = new Pedido();
        pedido.setCodigoOrden("ORD-" + System.currentTimeMillis());
        pedido.setEstudianteId(estudiante.getId());
        pedido.setCursoId(cursoActualizado.getId());
        pedido.setMonto(cursoActualizado.getPrecio());
        pedido.setEstado(EstadoPedido.REGISTRADO);
        pedido.setReservaExpiraEn(LocalDateTime.now().plusMinutes(MINUTOS_RESERVA));

        Pedido guardado = pedidoRepository.save(pedido);

        // 4. Crear preferencia en Mercado Pago. Si falla, la reserva no sirve para pagar:
        //    se libera la vacante y no queda un pedido REGISTRADO que bloquee el reintento.
        PreferenciaResponse pref = mercadoPagoClient.crearPreferencia(guardado, estudiante, cursoActualizado);
        if (pref.getId() == null || pref.getInitPoint() == null) {
            descartarReservaSinPago(guardado);
            throw new PagoNoVerificableException(
                    "No se pudo iniciar el pago en Mercado Pago. No se reservo la vacante; intenta nuevamente en unos minutos.");
        }
        guardado.setMpPreferenceId(pref.getId());
        guardado = pedidoRepository.save(guardado);
        guardado.setInitPoint(pref.getInitPoint());

        // Enriquecer datos para la respuesta
        enriquecerPedido(guardado, estudiante, cursoActualizado);

        log.info("[PEDIDOS] Pedido {} ({}) creado para el estudiante {}. Vacante reservada hasta {}. Preferencia MP {}",
                guardado.getCodigoOrden(), guardado.getId(), estudiante.getId(), guardado.getReservaExpiraEn(),
                guardado.getMpPreferenceId());
        return guardado;
    }

    /**
     * Decide que hacer con una reserva previa (REGISTRADO / PENDIENTE_PAGO) antes de cobrar de nuevo.
     * Devuelve el pedido a reutilizar (pagado o con URL de pago), o null si la reserva se libero
     * (vencida) y corresponde crear otra. Lanza PagoEnProcesoException si hay un pago en curso.
     */
    private Pedido reanudarReserva(UUID pedidoId, UsuarioDto estudiante) {
        Pedido pedido = pedidoRepository.findByIdForUpdate(pedidoId).orElse(null);
        if (pedido == null || pedido.getEstado() == EstadoPedido.CANCELADO) {
            return null;
        }
        if (estaPagado(pedido)) {
            throw new IllegalStateException("Ya estas matriculado en este curso. Revisalo en Mis cursos.");
        }

        // Estado real del cobro en Mercado Pago (fuente de verdad, no el estado local).
        List<Map<String, Object>> pagos;
        try {
            pagos = mercadoPagoClient.buscarPagosPorReferencia(pedido.getId().toString());
        } catch (PagoNoVerificableException ex) {
            if (pedido.getEstado() == EstadoPedido.PENDIENTE_PAGO) {
                // Habia un pago en curso y no se puede confirmar su resultado: no se cobra otra vez.
                throw new PagoNoVerificableException(
                        "No pudimos verificar el estado de tu pago anterior en Mercado Pago. Intenta nuevamente en unos minutos.");
            }
            log.warn("[PEDIDOS] No se pudo consultar Mercado Pago para el pedido {}; se reanuda la reserva sin verificar",
                    pedido.getCodigoOrden());
            pagos = List.of();
        }

        Map<String, Object> aprobado = primerPagoConEstado(pagos, ESTADOS_APROBADO);
        if (aprobado != null) {
            String paymentId = String.valueOf(aprobado.get("id"));
            log.info("[PEDIDOS] Pedido {}: Mercado Pago ya tiene el pago {} aprobado; se aplica en lugar de cobrar otra vez",
                    pedido.getCodigoOrden(), paymentId);
            PagarPedidoRequest req = new PagarPedidoRequest();
            req.setMpPaymentId(paymentId);
            req.setTipoComprobante(TipoComprobante.BOLETA);
            return validarYAplicar(pedido, paymentId, aprobado, req);
        }

        Map<String, Object> enProceso = primerPagoConEstado(pagos, ESTADOS_EN_PROCESO);
        if (enProceso != null) {
            if (pedido.getEstado() != EstadoPedido.PENDIENTE_PAGO) {
                pedido.setEstado(EstadoPedido.PENDIENTE_PAGO);
                pedido.setFechaActualizacion(LocalDateTime.now());
                pedidoRepository.save(pedido);
            }
            log.info("[PEDIDOS] Pedido {}: pago {} en proceso ({}); no se permite un nuevo cobro",
                    pedido.getCodigoOrden(), enProceso.get("id"), enProceso.get("status"));
            throw new PagoEnProcesoException(
                    "Tu pago esta en proceso de verificacion en Mercado Pago. No es necesario pagar de nuevo; revisa Mis cursos en unos minutos.");
        }

        // Sin pago aprobado ni en curso (no hubo pago o fue rechazado/cancelado): se puede reintentar.
        if (pedido.getEstado() == EstadoPedido.PENDIENTE_PAGO) {
            pedido.setEstado(EstadoPedido.REGISTRADO);
        }
        if (reservaVencida(pedido)) {
            log.info("[PEDIDOS] Reserva {} vencida sin pago: se libera la vacante antes de crear una nueva",
                    pedido.getCodigoOrden());
            cancelarReserva(pedido);
            return null;
        }

        String url = mercadoPagoClient.obtenerUrlCheckout(pedido.getMpPreferenceId()).orElse(null);
        if (url == null) {
            // Preferencia inexistente, vencida o fallida en el intento anterior: se crea otra para el MISMO pedido.
            CursoDto curso = cursoClient.obtenerCurso(pedido.getCursoId());
            PreferenciaResponse pref = mercadoPagoClient.crearPreferencia(pedido, estudiante, curso);
            if (pref.getId() == null || pref.getInitPoint() == null) {
                pedidoRepository.save(pedido);
                throw new PagoNoVerificableException(
                        "No se pudo reanudar el pago en Mercado Pago. Tu vacante sigue reservada; intenta nuevamente en unos minutos.");
            }
            pedido.setMpPreferenceId(pref.getId());
            url = pref.getInitPoint();
        }
        pedido.setFechaActualizacion(LocalDateTime.now());
        Pedido guardado = pedidoRepository.save(pedido);
        guardado.setInitPoint(url);
        enriquecerSilenciosamente(guardado);
        log.info("[PEDIDOS] Pago reanudado para el pedido {} (preferencia {}, reserva hasta {}). Sin nuevo pedido ni nuevo descuento de aforo",
                guardado.getCodigoOrden(), guardado.getMpPreferenceId(), guardado.getReservaExpiraEn());
        return guardado;
    }

    /** La preferencia no se pudo crear: libera la vacante y deja el pedido CANCELADO (nunca REGISTRADO inutil). */
    private void descartarReservaSinPago(Pedido pedido) {
        try {
            cancelarReserva(pedido);
            log.warn("[PEDIDOS] Pedido {} descartado: Mercado Pago no creo la preferencia; vacante liberada",
                    pedido.getCodigoOrden());
        } catch (Exception ex) {
            // La excepcion revierte la transaccion del checkout; la reserva queda para el vencimiento automatico.
            log.error("[PEDIDOS] No se pudo liberar la vacante del pedido {} tras fallar la preferencia: {}",
                    pedido.getCodigoOrden(), ex.getMessage());
        }
    }

    private static boolean estaPagado(Pedido p) {
        return p.getEstado() == EstadoPedido.PAGADO || p.getEstado() == EstadoPedido.CONFIRMADO;
    }

    private static boolean reservaVencida(Pedido p) {
        return p.getReservaExpiraEn() != null && p.getReservaExpiraEn().isBefore(LocalDateTime.now());
    }

    private static Map<String, Object> primerPagoConEstado(List<Map<String, Object>> pagos, Set<String> estados) {
        return pagos.stream()
                .filter(p -> p != null && estados.contains(String.valueOf(p.get("status")).toLowerCase(Locale.ROOT)))
                .findFirst()
                .orElse(null);
    }

    static final String MONEDA_ESPERADA = "PEN";
    static final int MINUTOS_RESERVA = 15;
    /** Un pago en proceso extiende la reserva, como maximo hasta este limite desde el registro. */
    static final int HORAS_MAXIMAS_PAGO_EN_PROCESO = 72;
    static final Set<String> ESTADOS_APROBADO = Set.of("approved");
    static final Set<String> ESTADOS_EN_PROCESO = Set.of("pending", "in_process", "authorized", "in_mediation");

    /**
     * Webhook: el pago se consulta SIEMPRE al proveedor y debe referenciar un pedido existente.
     * Devuelve null si el pago aun no esta aprobado.
     */
    @Transactional
    public Pedido procesarPagoMercadoPago(String paymentId) {
        Map<String, Object> pago = mercadoPagoClient.consultarPago(paymentId);
        String status = String.valueOf(pago.get("status")).toLowerCase(Locale.ROOT);
        if (!"approved".equals(status)) {
            if (ESTADOS_EN_PROCESO.contains(status)) {
                marcarPendienteDePago(pago);
            } else {
                log.info("[MERCADO PAGO] Pago {} en estado {} ({}) para el pedido {}: no se aplica",
                        paymentId, status, pago.get("status_detail"), pago.get("external_reference"));
            }
            return null;
        }
        Object externalRef = pago.get("external_reference");
        UUID pedidoId;
        try {
            pedidoId = UUID.fromString(String.valueOf(externalRef));
        } catch (IllegalArgumentException ex) {
            throw new PagoRechazadoException("El pago no referencia un pedido valido");
        }
        PagarPedidoRequest pagarRequest = new PagarPedidoRequest();
        pagarRequest.setMpPaymentId(paymentId);
        pagarRequest.setTipoComprobante(TipoComprobante.BOLETA);
        return confirmarConPagoConsultado(pedidoId, paymentId, pago, pagarRequest);
    }

    /** Webhook con pago en proceso: el pedido REGISTRADO pasa a PENDIENTE_PAGO (no se cobra otra vez). */
    private void marcarPendienteDePago(Map<String, Object> pago) {
        UUID pedidoId;
        try {
            pedidoId = UUID.fromString(String.valueOf(pago.get("external_reference")));
        } catch (IllegalArgumentException ex) {
            return;
        }
        pedidoRepository.findByIdForUpdate(pedidoId)
                .filter(p -> p.getEstado() == EstadoPedido.REGISTRADO)
                .ifPresent(p -> {
                    p.setEstado(EstadoPedido.PENDIENTE_PAGO);
                    p.setFechaActualizacion(LocalDateTime.now());
                    pedidoRepository.save(p);
                    log.info("[PEDIDOS] Pedido {} en PENDIENTE_PAGO: pago {} {}", p.getCodigoOrden(), pago.get("id"), pago.get("status"));
                });
    }

    /**
     * Confirmacion desde el frontend tras el retorno de Mercado Pago. Los parametros del
     * navegador NO son prueba: el pago se consulta al proveedor y se valida contra el pedido.
     */
    @Transactional
    public Pedido confirmarPagoVerificado(UUID pedidoId, PagarPedidoRequest request) {
        String paymentId = request != null ? request.getMpPaymentId() : null;
        if (paymentId == null || paymentId.isBlank()) {
            throw new PagoRechazadoException("Se requiere el identificador de pago de Mercado Pago");
        }
        String id = paymentId.trim();
        // Fila bloqueada antes de consultar: evita doble confirmacion concurrente (webhook + frontend).
        Pedido pedido = pedidoRepository.findByIdForUpdate(pedidoId)
                .orElseThrow(() -> new IllegalArgumentException("Pedido no encontrado con ID: " + pedidoId));
        Pedido yaConfirmado = resolverIdempotencia(pedido, id);
        if (yaConfirmado != null) {
            return yaConfirmado;
        }
        Map<String, Object> pago = mercadoPagoClient.consultarPago(id);
        return validarYAplicar(pedido, id, pago, request);
    }

    private Pedido confirmarConPagoConsultado(UUID pedidoId, String paymentId, Map<String, Object> pago,
                                              PagarPedidoRequest request) {
        Pedido pedido = pedidoRepository.findByIdForUpdate(pedidoId)
                .orElseThrow(() -> new PagoRechazadoException("El pago referencia un pedido inexistente"));
        Pedido yaConfirmado = resolverIdempotencia(pedido, paymentId);
        if (yaConfirmado != null) {
            return yaConfirmado;
        }
        return validarYAplicar(pedido, paymentId, pago, request);
    }

    private Pedido validarYAplicar(Pedido pedido, String paymentId, Map<String, Object> pago,
                                   PagarPedidoRequest request) {
        UUID pedidoId = pedido.getId();
        pedidoRepository.findFirstByMpPaymentId(paymentId)
                .filter(otro -> !otro.getId().equals(pedidoId))
                .ifPresent(otro -> {
                    throw new IllegalStateException("Este pago ya fue aplicado a otro pedido");
                });
        validarPagoContraPedido(pago, pedido, paymentId);
        return aplicarPago(pedido, paymentId, request);
    }

    /** Devuelve el pedido si ya esta pagado con el mismo pago (sin efectos repetidos); falla si no aplica. */
    private Pedido resolverIdempotencia(Pedido pedido, String paymentId) {
        if (pedido.getEstado() == EstadoPedido.PAGADO || pedido.getEstado() == EstadoPedido.CONFIRMADO) {
            if (paymentId.equals(pedido.getMpPaymentId())) {
                enriquecerSilenciosamente(pedido);
                return pedido;
            }
            throw new IllegalStateException("Este pedido ya fue pagado con otra operacion");
        }
        if (pedido.getEstado() == EstadoPedido.CANCELADO) {
            throw new IllegalStateException("No se puede pagar un pedido que fue cancelado");
        }
        return null;
    }

    static void validarPagoContraPedido(Map<String, Object> pago, Pedido pedido, String paymentId) {
        if (!paymentId.equals(String.valueOf(pago.get("id")))) {
            throw new PagoRechazadoException("La respuesta del proveedor no corresponde al pago solicitado");
        }
        if (!"approved".equalsIgnoreCase(String.valueOf(pago.get("status")))) {
            throw new PagoRechazadoException("El pago no esta aprobado (estado: " + pago.get("status") + ")");
        }
        if (!pedido.getId().toString().equalsIgnoreCase(String.valueOf(pago.get("external_reference")))) {
            throw new PagoRechazadoException("El pago no corresponde a este pedido");
        }
        if (!MONEDA_ESPERADA.equalsIgnoreCase(String.valueOf(pago.get("currency_id")))) {
            throw new PagoRechazadoException("Moneda del pago no valida");
        }
        BigDecimal monto;
        try {
            monto = new BigDecimal(String.valueOf(pago.get("transaction_amount")));
        } catch (NumberFormatException ex) {
            throw new PagoRechazadoException("Monto del pago no valido");
        }
        if (pedido.getMonto() == null || monto.compareTo(pedido.getMonto()) != 0) {
            throw new PagoRechazadoException("El monto pagado no coincide con el pedido");
        }
    }

    private Pedido aplicarPago(Pedido pedido, String paymentId, PagarPedidoRequest request) {
        pedido.setEstado(EstadoPedido.PAGADO);
        pedido.setMpPaymentId(paymentId);
        pedido.setFechaActualizacion(LocalDateTime.now());

        Pedido pedidoActualizado = pedidoRepository.save(pedido);

        // Obtener datos del estudiante y curso para comprobante y notificación
        UsuarioDto estudiante = authClient.obtenerUsuario(pedido.getEstudianteId());
        if (request != null) {
            if (request.getWhatsapp() != null && !request.getWhatsapp().isBlank()) {
                estudiante.setWhatsapp(request.getWhatsapp().trim());
            }
            if (request.getCorreo() != null && !request.getCorreo().isBlank()) {
                estudiante.setCorreo(request.getCorreo().trim());
            }
            if (request.getClienteNombres() != null && !request.getClienteNombres().isBlank()) {
                estudiante.setNombres(request.getClienteNombres().trim());
                estudiante.setApellidos("");
            }
        }
        CursoDto curso = cursoClient.obtenerCurso(pedido.getCursoId());

        // Generar comprobante electrónico y disparar envío por correo en segundo plano
        generarComprobante(pedidoActualizado, estudiante, curso, request);

        // Despachar / preparar notificación de WhatsApp mediante Meta Cloud API en segundo plano
        enviarNotificacionWhatsApp(pedidoActualizado, estudiante, curso);

        enriquecerPedido(pedidoActualizado, estudiante, curso);
        comprobanteRepository.findByPedidoId(pedidoActualizado.getId()).ifPresent(pedidoActualizado::setComprobante);
        return pedidoActualizado;
    }

    @Transactional
    public boolean reenviarWhatsApp(UUID pedidoId) {
        Pedido pedido = buscarPorId(pedidoId);
        UsuarioDto estudiante = authClient.obtenerUsuario(pedido.getEstudianteId());
        List<Notificacion> previas = notificacionRepository.findByPedidoId(pedidoId);
        if (!previas.isEmpty()) {
            String ultimoDestinatario = previas.get(previas.size() - 1).getDestinatario();
            if (ultimoDestinatario != null && !ultimoDestinatario.isBlank()) {
                estudiante.setWhatsapp(ultimoDestinatario);
            }
        }
        CursoDto curso = cursoClient.obtenerCurso(pedido.getCursoId());
        enviarNotificacionWhatsApp(pedido, estudiante, curso);
        return true;
    }

    public byte[] descargarComprobante(UUID pedidoId) {
        return comprobanteClient.descargarComprobante(pedidoId);
    }

    /** Estado de pago de un pedido (el frontend lo consulta tras volver de Mercado Pago). */
    public Map<String, Object> verificarEstadoMercadoPago(UUID pedidoId) {
        Pedido pedido = pedidoRepository.findById(pedidoId)
                .orElseThrow(() -> new IllegalArgumentException("Pedido no encontrado con ID: " + pedidoId));
        boolean pagado = pedido.getEstado() == EstadoPedido.PAGADO || pedido.getEstado() == EstadoPedido.CONFIRMADO;
        return Map.of("pedidoId", pedido.getId(), "estado", pedido.getEstado().name(), "pagado", pagado);
    }

    /**
     * Certificado de aprobacion: solo para pedidos pagados cuyo alumno tiene condicion APROBADO
     * en el libro de notas del curso. Todos los datos salen de los registros, no del cliente.
     */
    public byte[] generarCertificado(UUID pedidoId) {
        Pedido pedido = pedidoRepository.findById(pedidoId)
                .orElseThrow(() -> new IllegalArgumentException("Pedido no encontrado con ID: " + pedidoId));
        if (pedido.getEstado() != EstadoPedido.PAGADO && pedido.getEstado() != EstadoPedido.CONFIRMADO) {
            throw new IllegalStateException("El certificado se emite solo para matriculas pagadas");
        }
        Map<String, Object> nota = cursoClient.obtenerCalificacion(pedido.getCursoId(), pedido.getEstudianteId());
        if (nota == null || !"APROBADO".equals(String.valueOf(nota.get("condicion")))) {
            throw new IllegalStateException("El certificado estara disponible cuando el docente registre tu nota aprobatoria");
        }
        UsuarioDto estudiante = authClient.obtenerUsuario(pedido.getEstudianteId());
        CursoDto curso = cursoClient.obtenerCurso(pedido.getCursoId());
        String docente = "Docente del curso";
        try {
            UsuarioDto d = authClient.obtenerUsuario(curso.getDocenteId());
            docente = (d.getNombres() + " " + (d.getApellidos() == null ? "" : d.getApellidos())).trim();
        } catch (Exception ignored) {
        }
        Map<String, Object> datos = new java.util.HashMap<>();
        datos.put("pedidoId", pedido.getId().toString());
        datos.put("codigoCertificado", "CERT-" + pedido.getCodigoOrden().replaceAll("[^A-Za-z0-9]", "").toUpperCase());
        datos.put("estudiante", (estudiante.getNombres() + " " + (estudiante.getApellidos() == null ? "" : estudiante.getApellidos())).trim());
        datos.put("dni", estudiante.getDni());
        datos.put("curso", curso.getTitulo());
        datos.put("modalidad", curso.getModalidad());
        datos.put("docente", docente);
        datos.put("promedio", nota.get("promedioFinal"));
        datos.put("fecha", java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy")));
        return comprobanteClient.generarCertificado(datos);
    }

    /**
     * RF-08: libera automaticamente las vacantes de reservas no pagadas a los 15 minutos
     * (transaccion compensatoria). Corre cada minuto.
     */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "${pedidos.expiracion.intervalo-ms:60000}",
            initialDelayString = "${pedidos.expiracion.retraso-inicial-ms:30000}")
    public void expirarReservasVencidas() {
        List<Pedido> vencidos = pedidoRepository.findByEstadoInAndReservaExpiraEnBefore(
                List.of(EstadoPedido.REGISTRADO, EstadoPedido.PENDIENTE_PAGO), LocalDateTime.now());
        for (Pedido pedido : vencidos) {
            try {
                // Una transaccion por reserva: un fallo no afecta a las demas ni deja estados a medias.
                ResultadoExpiracion r = enTransaccion(() -> expirarReserva(pedido.getId()));
                log.info("[PEDIDOS] Reserva {} vencida: {}", pedido.getCodigoOrden(), r);
            } catch (Exception ex) {
                log.warn("[PEDIDOS] No se pudo procesar la reserva vencida {}: {}", pedido.getCodigoOrden(), ex.getMessage());
            }
        }
    }

    /** Resultado de revisar una reserva vencida. */
    public enum ResultadoExpiracion {
        /** Ya no estaba vencida o ya no estaba pendiente (otro proceso la resolvio). */
        OMITIDA,
        /** Mercado Pago tenia el pago aprobado: se confirmo la matricula en lugar de cancelar. */
        PAGO_APLICADO,
        /** Hay un pago en proceso: se marca PENDIENTE_PAGO y se extiende la reserva. */
        EXTENDIDA_PAGO_EN_PROCESO,
        /** Mercado Pago no respondio: no se cancela a ciegas, se reintenta en la siguiente pasada. */
        REINTENTAR,
        /** Sin pago aprobado ni en curso: pedido CANCELADO y vacante liberada. */
        CANCELADA
    }

    /**
     * Revisa una reserva vencida verificando antes el estado real del pago en Mercado Pago.
     * Solo cancela (y libera la vacante) si no hay pago aprobado ni en proceso.
     */
    ResultadoExpiracion expirarReserva(UUID pedidoId) {
        Pedido pedido = pedidoRepository.findByIdForUpdate(pedidoId).orElse(null);
        if (pedido == null
                || (pedido.getEstado() != EstadoPedido.REGISTRADO && pedido.getEstado() != EstadoPedido.PENDIENTE_PAGO)
                || !reservaVencida(pedido)) {
            return ResultadoExpiracion.OMITIDA;
        }
        List<Map<String, Object>> pagos;
        try {
            pagos = mercadoPagoClient.buscarPagosPorReferencia(pedido.getId().toString());
        } catch (PagoNoVerificableException ex) {
            return ResultadoExpiracion.REINTENTAR;
        }

        Map<String, Object> aprobado = primerPagoConEstado(pagos, ESTADOS_APROBADO);
        if (aprobado != null) {
            String paymentId = String.valueOf(aprobado.get("id"));
            PagarPedidoRequest req = new PagarPedidoRequest();
            req.setMpPaymentId(paymentId);
            req.setTipoComprobante(TipoComprobante.BOLETA);
            validarYAplicar(pedido, paymentId, aprobado, req);
            return ResultadoExpiracion.PAGO_APLICADO;
        }

        Map<String, Object> enProceso = primerPagoConEstado(pagos, ESTADOS_EN_PROCESO);
        LocalDateTime registro = pedido.getFechaRegistro() != null ? pedido.getFechaRegistro() : LocalDateTime.now();
        LocalDateTime limite = registro.plusHours(HORAS_MAXIMAS_PAGO_EN_PROCESO);
        if (enProceso != null && LocalDateTime.now().isBefore(limite)) {
            pedido.setEstado(EstadoPedido.PENDIENTE_PAGO);
            LocalDateTime nuevaExpiracion = LocalDateTime.now().plusMinutes(MINUTOS_RESERVA);
            pedido.setReservaExpiraEn(nuevaExpiracion.isAfter(limite) ? limite : nuevaExpiracion);
            pedido.setFechaActualizacion(LocalDateTime.now());
            pedidoRepository.save(pedido);
            return ResultadoExpiracion.EXTENDIDA_PAGO_EN_PROCESO;
        }
        if (enProceso != null) {
            log.warn("[PEDIDOS] Pedido {}: el pago {} sigue {} tras {} h; se libera la vacante",
                    pedido.getCodigoOrden(), enProceso.get("id"), enProceso.get("status"), HORAS_MAXIMAS_PAGO_EN_PROCESO);
        }
        cancelarReserva(pedido);
        return ResultadoExpiracion.CANCELADA;
    }

    /** Marca CANCELADO y libera la vacante. Si cursos-service falla, la transaccion se revierte. */
    private void cancelarReserva(Pedido pedido) {
        pedido.setEstado(EstadoPedido.CANCELADO);
        pedido.setFechaActualizacion(LocalDateTime.now());
        pedidoRepository.save(pedido);
        cursoClient.liberarAforo(pedido.getCursoId());
        log.info("[PEDIDOS] Pedido {} cancelado: vacante del curso {} liberada", pedido.getCodigoOrden(), pedido.getCursoId());
    }

    private <T> T enTransaccion(java.util.function.Supplier<T> accion) {
        if (transactionTemplate == null) {
            return accion.get();
        }
        return transactionTemplate.execute(status -> accion.get());
    }

    @Transactional
    public Pedido cancelar(UUID pedidoId) {
        Pedido pedido = buscarPorId(pedidoId);

        if (pedido.getEstado() == EstadoPedido.PAGADO || pedido.getEstado() == EstadoPedido.CONFIRMADO) {
            throw new IllegalStateException("No se puede cancelar un pedido que ya está PAGADO");
        }

        if (pedido.getEstado() == EstadoPedido.CANCELADO) {
            return pedido;
        }

        // Antes de liberar la vacante se confirma que Mercado Pago no tenga un cobro de este pedido.
        List<Map<String, Object>> pagos = mercadoPagoClient.buscarPagosPorReferencia(pedido.getId().toString());
        if (primerPagoConEstado(pagos, ESTADOS_APROBADO) != null) {
            throw new IllegalStateException("Este pedido ya tiene un pago aprobado en Mercado Pago; no se puede cancelar.");
        }
        if (primerPagoConEstado(pagos, ESTADOS_EN_PROCESO) != null) {
            throw new PagoEnProcesoException("Este pedido tiene un pago en proceso en Mercado Pago; espera su resultado antes de cancelar.");
        }

        pedido.setEstado(EstadoPedido.CANCELADO);
        pedido.setFechaActualizacion(LocalDateTime.now());
        Pedido pedidoCancelado = pedidoRepository.save(pedido);

        // Liberar la vacante en cursos-service
        cursoClient.liberarAforo(pedido.getCursoId());

        log.info("[PEDIDOS] Pedido {} cancelado por solicitud. Vacante liberada.", pedido.getCodigoOrden());
        return pedidoCancelado;
    }

    public List<Pedido> listar() {
        List<Pedido> pedidos = pedidoRepository.findAll();
        enriquecerListaPedidos(pedidos);
        return pedidos;
    }

    public Pedido buscarPorId(UUID id) {
        Pedido pedido = pedidoRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Pedido no encontrado con ID: " + id));
        enriquecerSilenciosamente(pedido);
        return pedido;
    }

    public List<Pedido> listarPorEstudiante(UUID estudianteId) {
        List<Pedido> pedidos = pedidoRepository.findByEstudianteId(estudianteId);
        enriquecerListaPedidos(pedidos);
        return pedidos;
    }

    public List<Pedido> listarParticipantesPorCurso(UUID cursoId) {
        List<Pedido> pedidos = pedidoRepository.findByCursoIdAndEstado(cursoId, EstadoPedido.PAGADO);
        enriquecerListaPedidos(pedidos);
        return pedidos;
    }

    /**
     * Enriquecimiento en lote (Batch): evita el problema N+1 de consultas HTTP y SQL.
     */
    private void enriquecerListaPedidos(List<Pedido> pedidos) {
        if (pedidos == null || pedidos.isEmpty()) {
            return;
        }

        try {
            Set<UUID> pedidoIds = pedidos.stream().map(Pedido::getId).filter(Objects::nonNull).collect(Collectors.toSet());
            Set<UUID> estudianteIds = pedidos.stream().map(Pedido::getEstudianteId).filter(Objects::nonNull).collect(Collectors.toSet());
            Set<UUID> cursoIds = pedidos.stream().map(Pedido::getCursoId).filter(Objects::nonNull).collect(Collectors.toSet());

            Map<UUID, Comprobante> comprobantesMap = comprobanteRepository.findByPedidoIdIn(pedidoIds)
                    .stream()
                    .collect(Collectors.toMap(Comprobante::getPedidoId, Function.identity(), (a, b) -> a));

            Map<UUID, UsuarioDto> usuariosMap = authClient.obtenerUsuariosPorIds(estudianteIds);
            Map<UUID, CursoDto> cursosMap = cursoClient.obtenerCursosPorIds(cursoIds);

            for (Pedido pedido : pedidos) {
                UsuarioDto estudiante = usuariosMap.get(pedido.getEstudianteId());
                CursoDto curso = cursosMap.get(pedido.getCursoId());
                enriquecerPedido(pedido, estudiante, curso);
                Comprobante comp = comprobantesMap.get(pedido.getId());
                if (comp != null) {
                    pedido.setComprobante(comp);
                }
            }
        } catch (Exception ex) {
            pedidos.forEach(this::enriquecerSilenciosamente);
        }
    }

    private void enriquecerSilenciosamente(Pedido pedido) {
        try {
            UsuarioDto estudiante = authClient.obtenerUsuario(pedido.getEstudianteId());
            CursoDto curso = cursoClient.obtenerCurso(pedido.getCursoId());
            enriquecerPedido(pedido, estudiante, curso);
            comprobanteRepository.findByPedidoId(pedido.getId()).ifPresent(pedido::setComprobante);
        } catch (Exception ignored) {
        }
    }

    private void enriquecerPedido(Pedido pedido, UsuarioDto estudiante, CursoDto curso) {
        if (estudiante != null) {
            pedido.setEstudiante(estudiante);
            pedido.setEstudianteNombre((estudiante.getNombres() + " " + (estudiante.getApellidos() != null ? estudiante.getApellidos() : "")).trim());
        }
        if (curso != null) {
            pedido.setCursoTitulo(curso.getTitulo());
            pedido.setHorario(curso.getHorario());
            pedido.setModalidad(curso.getModalidad());
            pedido.setEnlaceClase(curso.getEnlaceClase());
            pedido.setDireccionClase(curso.getDireccionClase());
            pedido.setAula(curso.getAula());
        }
    }

    private void generarComprobante(Pedido pedido, UsuarioDto estudiante, CursoDto curso, PagarPedidoRequest request) {
        if (comprobanteRepository.findByPedidoId(pedido.getId()).isPresent()) {
            return;
        }

        TipoComprobante tipo = (request != null && request.getTipoComprobante() != null)
                ? request.getTipoComprobante()
                : TipoComprobante.BOLETA;

        BigDecimal montoTotal = pedido.getMonto();
        BigDecimal montoSubtotal = montoTotal.divide(BigDecimal.valueOf(1.18), 2, RoundingMode.HALF_UP);
        BigDecimal montoIgv = montoTotal.subtract(montoSubtotal);

        Comprobante comprobante = new Comprobante();
        comprobante.setPedidoId(pedido.getId());
        comprobante.setSerie(tipo == TipoComprobante.FACTURA ? "F001" : "B001");
        comprobante.setNumeroCorrelativo((int) (System.currentTimeMillis() % 100000));
        comprobante.setTipoComprobante(tipo);
        comprobante.setMontoSubtotal(montoSubtotal);
        comprobante.setMontoIgv(montoIgv);
        comprobante.setMontoTotal(montoTotal);
        comprobante.setPdfUrl("/api/comprobantes/" + pedido.getId() + "/descargar");
        comprobante.setEstadoEmail("PENDIENTE");

        if (tipo == TipoComprobante.FACTURA && request != null) {
            comprobante.setRucCliente(request.getRucCliente());
            comprobante.setRazonSocial(request.getRazonSocial());
        }

        Comprobante guardado = comprobanteRepository.save(comprobante);
        pedido.setComprobante(guardado);

        // FastAPI owns PDF generation and its single email dispatch.
        // The remote service deduplicates by pedidoId, so a later retry is safe.
        // Un fallo del comprobante NO revierte el pago: Mercado Pago ya cobro y la matricula debe quedar
        // registrada. El comprobante queda FALLIDO para reenviarlo.
        try {
            comprobanteClient.emitirYEnviarComprobante(pedido, estudiante, curso, tipo,
                    comprobante.getRucCliente(), comprobante.getRazonSocial());
            guardado.setEstadoEmail("ENVIADO");
        } catch (RemoteServiceException ex) {
            guardado.setEstadoEmail("FALLIDO");
            log.error("[FACTURACION] Pago de la orden {} aplicado, pero el comprobante no se pudo emitir: queda FALLIDO para reenviarlo",
                    pedido.getCodigoOrden());
        }
        comprobanteRepository.save(guardado);

        if ("ENVIADO".equals(guardado.getEstadoEmail())) {
            System.out.printf("[FACTURACION] Comprobante %s (%s-%06d) generado y enviado para la orden %s. Total: S/ %.2f. Correo: %s%n",
                    tipo, guardado.getSerie(), guardado.getNumeroCorrelativo(), pedido.getCodigoOrden(),
                    montoTotal, estudiante.getCorreo());
        }
    }

    private void enviarNotificacionWhatsApp(Pedido pedido, UsuarioDto estudiante, CursoDto curso) {
        String datosClase = obtenerDatosClase(curso);
        String mensaje = String.format("🎉 Hola %s! Tu matrícula en el curso '%s' ha sido confirmada con éxito.\n\n📅 Horario: %s\n%s\n🔖 Código: %s\n🏛️ Acceso aula: %s/mis-cursos",
                estudiante.getNombres(), curso.getTitulo(), curso.getHorario(), datosClase, pedido.getCodigoOrden(), frontendUrl);

        Notificacion notificacion = new Notificacion();
        notificacion.setPedidoId(pedido.getId());
        notificacion.setCanal("WHATSAPP");
        notificacion.setDestinatario(estudiante.getWhatsapp());
        notificacion.setTipo("BIENVENIDA");
        notificacion.setMensaje(mensaje);
        notificacion.setEstado("PENDIENTE");
        notificacion.setIntentos(1);

        Notificacion guardada = notificacionRepository.save(notificacion);

        // Despacho asíncrono mediante Meta WhatsApp Cloud API para no bloquear la transacción
        CompletableFuture.runAsync(() -> {
            try {
                boolean enviado = whatsAppCloudService.enviarNotificacionBienvenida(pedido, estudiante, curso, guardada);
                if (enviado) {
                    guardada.setEstado("ENVIADO");
                }
                notificacionRepository.save(guardada);
            } catch (Exception ignored) {
            }
        });
    }

    private String obtenerDatosClase(CursoDto curso) {
        if ("PRESENCIAL".equalsIgnoreCase(curso.getModalidad())) {
            String direccion = curso.getDireccionClase() != null && !curso.getDireccionClase().isBlank()
                    ? curso.getDireccionClase()
                    : "Se publicara pronto";
            String aula = curso.getAula() != null && !curso.getAula().isBlank()
                    ? ". Aula: " + curso.getAula()
                    : "";
            return "Lugar de clase: " + direccion + aula;
        }

        String enlace = curso.getEnlaceClase() != null && !curso.getEnlaceClase().isBlank()
                ? curso.getEnlaceClase()
                : "Se publicara pronto";
        return "Enlace de clase: " + enlace;
    }
}
