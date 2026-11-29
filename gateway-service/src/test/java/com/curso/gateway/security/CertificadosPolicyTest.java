package com.curso.gateway.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Reglas del gateway para certificados academicos (fusion con develop). */
class CertificadosPolicyTest {

    private static AccessPolicy.Regla regla(String method, String path) {
        return AccessPolicy.evaluar(method, path).orElseThrow().regla();
    }

    @Test
    void verificacionPorCodigoEsPublica() {
        AccessPolicy.Regla r = regla("GET", "/api/cursos/certificados/verificacion/DWI-ABCD-EFGH-IJKL");
        assertEquals(AccessPolicy.Tipo.PUBLICO, r.tipo());
    }

    @Test
    void administracionSoloAdmin() {
        AccessPolicy.Regla emision = regla("POST", "/api/cursos/certificados/admin/emisiones");
        assertEquals(AccessPolicy.Tipo.ROLES, emision.tipo());
        assertTrue(emision.roles().contains(AccessPolicy.Rol.ADMIN));
        assertFalse(emision.roles().contains(AccessPolicy.Rol.DOCENTE));
        assertFalse(emision.roles().contains(AccessPolicy.Rol.ESTUDIANTE));
    }

    @Test
    void misCertificadosYDescargaExigenSesion() {
        for (String path : new String[]{"/api/cursos/certificados/mios",
                "/api/cursos/certificados/7d7a4a0e-1111-2222-3333-444444444444/descarga"}) {
            AccessPolicy.Regla r = regla("GET", path);
            assertEquals(AccessPolicy.Tipo.ROLES, r.tipo(), path);
            assertTrue(r.roles().contains(AccessPolicy.Rol.ESTUDIANTE), path);
        }
    }

    @Test
    void detalleDeCursoSigueSiendoPublico() {
        assertEquals(AccessPolicy.Tipo.PUBLICO,
                regla("GET", "/api/cursos/7d7a4a0e-1111-2222-3333-444444444444").tipo());
    }
}
