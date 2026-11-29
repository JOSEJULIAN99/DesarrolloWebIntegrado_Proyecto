# Despliegue Multi-Nube en 5 Sistemas (Plataformas Independientes)

Esta arquitectura distribuye la plataforma completa en **5 sistemas en la nube** (más PostgreSQL en Supabase), usando contenedores Docker independientes y variables de entorno compartidas.

## 1. Reparto en 5 Sistemas

| # | Sistema / Nube | Servicio(s) | Archivo listo en el repo | Salud |
| :-: | :--- | :--- | :--- | :--- |
| **1** | **Azure** *(Container Apps)* | `gateway-service` | `deploy/azure/desplegar-gateway.ps1` + `.env.example` | `/actuator/health` |
| **2** | **AWS** *(EC2 + Docker + Caddy)* | `pedidos-service` + `whatsapp-service` | `deploy/aws/docker-compose.yml` + `Caddyfile` | `/actuator/health` y `/health` |
| **3** | **Render** *(Docker Web Service)* | `auth-service` *(y opcional `cursos-service`)* | `render.yaml` | `/actuator/health` |
| **4** | **Railway** *(Docker)* | `comprobantes-service` | `comprobantes-service/railway.json` | `/health` |
| **5** | **Netlify** *(Frontend)* o **Fly.io** *(5ta nube backend)* | Frontend Angular en Netlify (`frontend/netlify.toml`) y/o `cursos-service` en Fly.io (`deploy/fly/fly.cursos.toml`) | `frontend/netlify.toml` / `deploy/fly/fly.cursos.toml` | HTTPS SPA / `/actuator/health` |

## 2. ¿Qué pasa si falla 1 de los sistemas? (Aislamiento de Fallos)

| Si falla... | ¿Se cae todo? | Qué sigue funcionando | Qué se afecta |
| :--- | :---: | :--- | :--- |
| **1. Gateway (Azure)** | **Sí** *(crítico)* | Nada hacia el navegador | Todo el tráfico web y webhook de Mercado Pago pasa por aquí. Por eso usa `min-replicas=1`. |
| **2. Auth (Render)** | **No** *(parcial)* | Catálogo público y sesiones JWT activas ya emitidas (hasta 60 min) | Nuevos logins, registros y lectura de datos de usuario. |
| **3. Cursos (Render / Fly.io)** | **No** *(parcial)* | Login, gestión de usuarios y consultas de pedidos previos | Catálogo, aula virtual, notas, asistencias y certificados. |
| **4. Pedidos / WhatsApp (AWS)** | **No** *(parcial)* | Catálogo público, login de estudiantes, aula virtual (si ya se validó) | Nuevas compras, checkout, webhook de pago y OTP 2FA (Admin/Docente). |
| **5. Comprobantes (Railway)** | **No** *(parcial)* | Catálogo, login, aula, notas y asistencias | Emisión/descarga de PDF de boletas/facturas y certificados. |
| **Frontend (Netlify)** | **No** *(backend vivo)* | Toda la API REST y webhooks de Mercado Pago siguen activos | La interfaz web para el navegador. |

## 3. Adaptaciones técnicas aplicadas para 5 Nubes

1. **Timeouts multi-nube configurables (`HTTP_CLIENT_CONNECT_TIMEOUT_MS=10000`, `HTTP_CLIENT_READ_TIMEOUT_MS=30000/45000`):**
   Evita errores falsos por latencia HTTPS entre nubes o *cold starts* en planes gratuitos de Render y Railway (`MatriculaClient`, `UsuarioClient`, `WhatsappOtpClient`, `ComprobanteClient`, `AuthClient`, `CursoClient`).
2. **Monitor centralizado en el Gateway (`GET /api/seguridad/servicios`, rol ADMIN):**
   Consulta en paralelo el estado de los 5 microservicios remotos y devuelve `estadoGlobal` (`UP`, `DEGRADED` o `DOWN`), estado individual y latencia en milisegundos.
3. **Descriptores declarativos por nube:**
   - Azure: `deploy/azure/desplegar-gateway.ps1` + `deploy/azure/.env.example`
   - AWS: `deploy/aws/docker-compose.yml` + `deploy/aws/Caddyfile` + `deploy/aws/.env.example`
   - Render: `render.yaml`
   - Railway: `comprobantes-service/railway.json`
   - Netlify / Fly.io: `frontend/netlify.toml` + `deploy/fly/fly.cursos.toml`
