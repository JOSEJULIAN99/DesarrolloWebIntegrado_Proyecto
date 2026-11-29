package com.curso.pedidos.service;

import com.curso.pedidos.client.AuthClient;
import com.curso.pedidos.client.ComprobanteClient;
import com.curso.pedidos.client.CursoClient;
import com.curso.pedidos.client.MercadoPagoClient;
import com.curso.pedidos.dto.CursoDto;
import com.curso.pedidos.dto.UsuarioDto;
import com.curso.pedidos.entity.EstadoPedido;
import com.curso.pedidos.entity.Notificacion;
import com.curso.pedidos.entity.Pedido;
import com.curso.pedidos.entity.TipoComprobante;
import com.curso.pedidos.repository.ComprobanteRepository;
import com.curso.pedidos.repository.NotificacionRepository;
import com.curso.pedidos.repository.PedidoRepository;
import com.curso.pedidos.security.JwtVerifier;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Dobles de prueba manuales (sin Mockito, igual que PagoVerificacionTest): repositorio de pedidos
 * en memoria y clientes HTTP con contadores. Permiten comprobar que no se crean pedidos duplicados
 * ni se descuenta / libera aforo de mas.
 */
final class PedidosFakes {

    static final JwtVerifier JWT = new JwtVerifier(new ObjectMapper(), Clock.systemUTC(),
            "test-secret-change-me-please-32-chars", "test");

    final Map<UUID, Pedido> pedidos = new LinkedHashMap<>();
    final UUID estudianteId = UUID.randomUUID();
    final UUID cursoId = UUID.randomUUID();
    final BigDecimal precio = new BigDecimal("1.50");

    final AtomicInteger descuentosAforo = new AtomicInteger();
    final AtomicInteger liberacionesAforo = new AtomicInteger();
    final AtomicInteger comprobantesEmitidos = new AtomicInteger();
    boolean liberarAforoFalla;
    boolean comprobanteFalla;
    com.curso.pedidos.entity.Comprobante ultimoComprobante;

    final UsuarioDto alumno = new UsuarioDto();
    final CursoDto curso = new CursoDto();

    final PedidoRepository pedidoRepository;
    final ComprobanteRepository comprobanteRepository;
    final NotificacionRepository notificacionRepository;
    final AuthClient authClient;
    final CursoClient cursoClient;
    final ComprobanteClient comprobanteClient;
    final WhatsAppCloudService whatsApp;

    PedidosFakes() {
        alumno.setId(estudianteId);
        alumno.setNombres("Alumno");
        alumno.setCorreo("alumno@example.invalid");
        alumno.setWhatsapp("+51900000000");
        curso.setId(cursoId);
        curso.setTitulo("Curso");
        curso.setModalidad("VIRTUAL");
        curso.setPrecio(precio);

        pedidoRepository = proxy(PedidoRepository.class, name -> switch (name) {
            case "findByIdForUpdate", "findById" -> args -> Optional.ofNullable(pedidos.get((UUID) args[0]));
            case "findByEstudianteId" -> args -> pedidos.values().stream()
                    .filter(p -> args[0].equals(p.getEstudianteId())).toList();
            case "findFirstByMpPaymentId" -> args -> pedidos.values().stream()
                    .filter(p -> args[0].equals(p.getMpPaymentId())).findFirst();
            case "findByEstadoInAndReservaExpiraEnBefore" -> args -> {
                @SuppressWarnings("unchecked")
                Collection<EstadoPedido> estados = (Collection<EstadoPedido>) args[0];
                LocalDateTime limite = (LocalDateTime) args[1];
                return new ArrayList<>(pedidos.values().stream()
                        .filter(p -> estados.contains(p.getEstado()) && p.getReservaExpiraEn() != null
                                && p.getReservaExpiraEn().isBefore(limite)).toList());
            };
            case "findAll" -> args -> new ArrayList<>(pedidos.values());
            case "save" -> args -> {
                Pedido p = (Pedido) args[0];
                if (p.getId() == null) {
                    p.setId(UUID.randomUUID());
                }
                pedidos.put(p.getId(), p);
                return p;
            };
            default -> null;
        });
        comprobanteRepository = proxy(ComprobanteRepository.class, name -> switch (name) {
            case "findByPedidoId" -> args -> Optional.empty();
            case "save" -> args -> {
                ultimoComprobante = (com.curso.pedidos.entity.Comprobante) args[0];
                return args[0];
            };
            default -> null;
        });
        notificacionRepository = proxy(NotificacionRepository.class, name -> switch (name) {
            case "save" -> args -> args[0];
            case "findByPedidoId" -> args -> List.of();
            default -> null;
        });
        authClient = new AuthClient("http://auth.invalid", JWT) {
            @Override
            public UsuarioDto obtenerUsuario(UUID usuarioId) {
                return alumno;
            }
        };
        cursoClient = new CursoClient("http://cursos.invalid", JWT) {
            @Override
            public CursoDto obtenerCurso(UUID id) {
                return curso;
            }

            @Override
            public CursoDto descontarAforo(UUID id) {
                descuentosAforo.incrementAndGet();
                return curso;
            }

            @Override
            public CursoDto liberarAforo(UUID id) {
                if (liberarAforoFalla) {
                    throw new IllegalStateException("cursos-service no disponible");
                }
                liberacionesAforo.incrementAndGet();
                return curso;
            }
        };
        comprobanteClient = new ComprobanteClient("http://pdf.invalid") {
            @Override
            public void emitirYEnviarComprobante(Pedido p, UsuarioDto e, CursoDto c, TipoComprobante t, String ruc, String rs) {
                if (comprobanteFalla) {
                    throw new com.curso.pedidos.exception.RemoteServiceException("No se pudo confirmar el envio del comprobante.");
                }
                comprobantesEmitidos.incrementAndGet();
            }
        };
        whatsApp = new WhatsAppCloudService(false, "http://meta.invalid", "v21.0", "", "", "") {
            @Override
            public boolean enviarNotificacionBienvenida(Pedido p, UsuarioDto e, CursoDto c, Notificacion n) {
                return false;
            }
        };
    }

    PedidoService service(MercadoPagoClient mp) {
        return new PedidoService(pedidoRepository, comprobanteRepository, notificacionRepository,
                authClient, cursoClient, mp, comprobanteClient, whatsApp);
    }

    /** Pedido existente del alumno en el curso. */
    Pedido pedido(EstadoPedido estado, LocalDateTime expira, String preferenceId) {
        Pedido p = new Pedido();
        p.setId(UUID.randomUUID());
        p.setCodigoOrden("ORD-" + p.getId().toString().substring(0, 8));
        p.setEstudianteId(estudianteId);
        p.setCursoId(cursoId);
        p.setMonto(precio);
        p.setEstado(estado);
        p.setReservaExpiraEn(expira);
        p.setMpPreferenceId(preferenceId);
        pedidos.put(p.getId(), p);
        return p;
    }

    long activos() {
        return pedidos.values().stream().filter(p -> p.getEstado() != EstadoPedido.CANCELADO).count();
    }

    static Map<String, Object> pago(long id, String status, Pedido pedido, String monto) {
        Map<String, Object> pago = new LinkedHashMap<>();
        pago.put("id", id);
        pago.put("status", status);
        pago.put("external_reference", pedido.getId().toString());
        pago.put("transaction_amount", Double.parseDouble(monto));
        pago.put("currency_id", "PEN");
        return pago;
    }

    @SuppressWarnings("unchecked")
    static <T> T proxy(Class<T> type, Function<String, Function<Object[], Object>> handlers) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (p, method, args) -> {
            Function<Object[], Object> h = handlers.apply(method.getName());
            if (h != null) {
                return h.apply(args);
            }
            if (method.getName().equals("toString")) {
                return type.getSimpleName() + "Fake";
            }
            throw new UnsupportedOperationException(method.getName());
        });
    }
}
