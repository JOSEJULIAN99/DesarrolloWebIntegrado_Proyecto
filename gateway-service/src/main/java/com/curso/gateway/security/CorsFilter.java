package com.curso.gateway.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

@Component
@Order(2)
/** Capa 2: CORS con lista blanca exacta de origenes (CORS_ALLOWED_ORIGINS). */
public class CorsFilter extends OncePerRequestFilter {

    private static final String METHODS = "GET,POST,PUT,PATCH,DELETE,OPTIONS";
    // Idempotency-Key: decisiones academicas y emision de certificados (reintentos idempotentes).
    private static final String HEADERS = "Authorization,Content-Type,Accept,X-Requested-With,X-Request-Id,Idempotency-Key";

    private final Set<String> allowedOrigins;
    private final boolean allowCredentials;

    public CorsFilter(
            @Value("${security.cors.allowed-origins:${CORS_ALLOWED_ORIGINS:http://localhost:3000,http://localhost:5173}}") String allowedOrigins,
            @Value("${security.cors.allow-credentials:${CORS_ALLOW_CREDENTIALS:true}}") boolean allowCredentials) {
        this.allowedOrigins = Arrays.stream(allowedOrigins.split(","))
                .map(String::trim)
                .filter(item -> !item.isBlank())
                .collect(Collectors.toSet());
        if (allowCredentials && this.allowedOrigins.contains("*")) {
            throw new IllegalStateException("CORS: no se puede usar '*' junto con credenciales. Liste los origenes exactos.");
        }
        this.allowCredentials = allowCredentials;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String origin = request.getHeader("Origin");
        if (origin != null && allowedOrigins.contains(origin)) {
            response.setHeader("Access-Control-Allow-Origin", origin);
            response.setHeader("Vary", "Origin");
            response.setHeader("Access-Control-Allow-Methods", METHODS);
            response.setHeader("Access-Control-Allow-Headers", HEADERS);
            response.setHeader("Access-Control-Max-Age", "3600");
            response.setHeader("Access-Control-Expose-Headers", "X-Request-Id,Retry-After");
            if (allowCredentials) {
                response.setHeader("Access-Control-Allow-Credentials", "true");
            }
        }

        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            if (origin != null && !allowedOrigins.contains(origin)) {
                JsonErrors.write(response, HttpServletResponse.SC_FORBIDDEN, "Forbidden", "Origen no permitido por CORS");
                return;
            }
            response.setStatus(HttpServletResponse.SC_OK);
            return;
        }

        // El Gateway es el único responsable de CORS: se ignoran las cabeceras CORS que
        // devuelvan los microservicios (p. ej. @CrossOrigin("*")), ya que una respuesta con
        // dos valores en Access-Control-Allow-Origin es rechazada por el navegador.
        filterChain.doFilter(request, new IgnoreDownstreamCorsResponse(response));
    }

    private static boolean isCorsHeader(String name) {
        return name != null && name.toLowerCase(Locale.ROOT).startsWith("access-control-");
    }

    private static final class IgnoreDownstreamCorsResponse extends HttpServletResponseWrapper {
        IgnoreDownstreamCorsResponse(HttpServletResponse response) {
            super(response);
        }

        @Override
        public void setHeader(String name, String value) {
            if (!isCorsHeader(name)) {
                super.setHeader(name, value);
            }
        }

        @Override
        public void addHeader(String name, String value) {
            if (!isCorsHeader(name)) {
                super.addHeader(name, value);
            }
        }
    }
}
