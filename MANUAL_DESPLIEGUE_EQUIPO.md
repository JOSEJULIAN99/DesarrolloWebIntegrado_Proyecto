# Manual de despliegue del equipo — un proveedor por integrante

Plataforma de cursos (Desarrollo Web Integrado). Rama a desplegar: **`main`** (después de fusionar `release/integracion-final`).

Cada integrante despliega su parte **en su propia cuenta y en un proveedor distinto**. Los servicios se comunican por HTTPS público,
protegidos con JWT (`JWT_SECRET`) y con la clave interna (`INTERNAL_API_KEY`). Solo el **gateway** y el **frontend** los usa el navegador.

## 0. Reparto

| Integrante | Proveedor (plan gratuito) | Qué despliega | URL que entrega al equipo |
| --- | --- | --- | --- |
| **Miguel** (dueño del repo) | **Azure for Students** — Container Apps | `gateway-service` (único público para el navegador) | `https://<gateway>.<region>.azurecontainerapps.io` |
| **Jose** | **AWS** — EC2 (plan Free) | `pedidos-service` + `whatsapp-service` (necesita disco persistente y Chromium) | `https://pedidos.<ip>.sslip.io` y `https://whatsapp.<ip>.sslip.io` |
| **Carlo** | **Render** (cuenta de Carlo) | `auth-service` | `https://<auth>.onrender.com` |
| **Dante** | **Render** (cuenta de Dante) | `cursos-service` | `https://<cursos>.onrender.com` |
| **Gean** | **Railway** + **Netlify** + **Supabase** | `comprobantes-service`, frontend Angular y migraciones de la BD | `https://<comprobantes>.up.railway.app` y `https://<sitio>.netlify.app` |

Por qué este reparto:

- **whatsapp-service** guarda la sesión de WhatsApp en disco y ejecuta Chromium (≈ 500 MB de RAM). Render y Railway gratis
  borran el disco al reiniciar, así que va en una VM de AWS. `pedidos-service` comparte esa VM porque es el servicio que más memoria necesita.
- **gateway** debe estar siempre encendido (el navegador y el webhook de Mercado Pago entran por él). Azure Container Apps,
  con 1 réplica mínima, lo mantiene activo pagando con los US$ 100 de crédito de Azure for Students.
- **auth** y **cursos** en Render gratis: cada cuenta tiene 750 horas/mes, suficientes para 1 servicio encendido todo el mes.
- **comprobantes** (Python, muy liviano) en Railway: el plan Free da US$ 1/mes y duerme el servicio cuando no se usa; solo se llama al confirmar un pago.

### Condiciones de cada plan gratuito (verificadas en noviembre de 2026)

| Proveedor | ¿Pide tarjeta? | Límite que importa |
| --- | --- | --- |
| Netlify | No | Sitios estáticos gratis |
| Render | No | El servicio se duerme tras 15 min sin tráfico y tarda ≈ 1 min en despertar; 512 MB de RAM; disco temporal |
| Railway | No | Prueba de 30 días con US$ 5; luego US$ 1/mes y los servicios duermen cuando no se usan |
| Azure for Students | No (correo de la UTP) | US$ 100 de crédito por 12 meses; al agotarse, la suscripción se desactiva (no cobra) |
| AWS (cuenta nueva, plan Free) | La mayoría de cuentas nuevas no la necesita, pero AWS puede pedirla para verificar | US$ 100 (hasta US$ 200) de crédito por 6 meses; en el plan Free no se cobra, la cuenta se cierra al acabarse |

> **Importante:** los servicios gratuitos de Render se duermen. Los servicios llaman entre sí con timeouts cortos (3 s en algunos casos),
> así que **auth y cursos deben recibir un ping cada 10 minutos** (paso R5). Sin eso, el primer inicio de sesión o la emisión de certificados falla.

---

## 1. Preparación común (todos, una sola vez)

### 1.1 Antes de empezar: rotar credenciales filtradas (Carlo y Miguel)

El historial público de Git contiene secretos antiguos. Aunque ya no estén en el código, hay que invalidarlos:

1. **Carlo:** en <https://myaccount.google.com/apppasswords> elimina la contraseña de aplicación de `carlokasike333@gmail.com`
   (la del commit `7dfeb1f`) y crea una nueva. Esa nueva va en `SPRING_MAIL_PASSWORD` y `SMTP_PASSWORD`.
2. **Miguel:** en Mercado Pago revoca el token `APP_USR-…` que aparece en `test/fullstack-angular` y usa solo credenciales `TEST-…`.
3. **Dueño de Supabase:** cambia la contraseña de la base de datos (Project Settings → Database → Reset password).

### 1.2 Secretos compartidos (Miguel los genera y los envía por mensaje privado)

```bash
openssl rand -base64 48   # -> JWT_SECRET
openssl rand -base64 48   # -> INTERNAL_API_KEY
```

En Windows sin openssl, usa PowerShell:

```powershell
$b = New-Object byte[] 48; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b); [Convert]::ToBase64String($b)
```

**El mismo valor** de `JWT_SECRET` y de `INTERNAL_API_KEY` va en **todos** los servicios. No los publiquen en el grupo
ni en capturas.

### 1.3 Variables comunes a los servicios Java (auth, cursos, pedidos, gateway)

```
SPRING_PROFILES_ACTIVE=prod
JWT_SECRET=<compartido>
JWT_EXPIRATION_MINUTES=60
INTERNAL_API_KEY=<compartido>
```

Base de datos (auth, cursos y pedidos; **no** el gateway):

```
DB_URL=jdbc:postgresql://aws-0-<region>.pooler.supabase.com:5432/postgres?sslmode=require
DB_USERNAME=postgres.<ref-proyecto>
DB_PASSWORD=<contraseña nueva de Supabase>
DB_POOL_SIZE=2
SPRING_JPA_HIBERNATE_DDL_AUTO=none
```

`DB_POOL_SIZE=2` es para que los 3 servicios no agoten las conexiones del pooler gratuito de Supabase.

### 1.4 Tabla de URLs (llénenla en un mensaje fijado del grupo)

Cada integrante pega su URL **apenas su servicio responda**. Los demás la copian en sus variables `*_SERVICE_URL`.

| Variable | Valor | Quién la entrega |
| --- | --- | --- |
| `AUTH_SERVICE_URL` | `https://...onrender.com` | Carlo |
| `CURSOS_SERVICE_URL` | `https://...onrender.com` | Dante |
| `PEDIDOS_SERVICE_URL` | `https://pedidos.<ip>.sslip.io` | Jose |
| `WHATSAPP_SERVICE_URL` | `https://whatsapp.<ip>.sslip.io` | Jose |
| `COMPROBANTES_SERVICE_URL` | `https://...up.railway.app` | Gean |
| Gateway público | `https://...azurecontainerapps.io` | Miguel |
| Frontend | `https://...netlify.app` | Gean |

Las URLs van **sin `/` al final**.

### 1.5 Orden de trabajo

```
1. Miguel: fusiona la rama en main y hace públicas las imágenes (sección M1-M2)
2. Gean: base de datos lista (G1)
3. En paralelo: Carlo (auth), Dante (cursos), Jose (pedidos+whatsapp), Gean (comprobantes)
   -> pueden arrancar con URLs provisionales; cada uno publica la suya en la tabla
4. Miguel: gateway con todas las URLs (M3)
5. Gean: frontend en Netlify apuntando al gateway (G3)
6. Ajustes finales con la URL de Netlify: CORS (Miguel), Mercado Pago (Jose), certificados (Dante)
7. Todos: lista de verificación (sección 8)
```

---

## 2. Miguel — repositorio y gateway en Azure

### M1. Subir la rama y fusionar en `main`

La rama `release/integracion-final` ya contiene `integracion/ramas-equipo` + `develop` + `feature/certificaciones-academicas`,
los conflictos resueltos y las mejoras de despliegue. Si Jose ya la subió, salta al punto 3.

1. Jose sube la rama desde el paquete (`.bundle`) que se le entregó:
   ```bash
   git clone https://github.com/MiguelAlarconDev/DesarrolloWebIntegrado_Proyecto.git
   cd DesarrolloWebIntegrado_Proyecto
   git fetch /ruta/release-integracion-final.bundle release/integracion-final:release/integracion-final
   git push -u origin release/integracion-final
   ```
2. En GitHub: **Pull requests → New** → base `main` ← compare `release/integracion-final` → **Create pull request**.
3. Espera a que la CI quede en verde y pulsa **Merge**. Al llegar a `main`, la CI publica las 6 imágenes en
   `ghcr.io/miguelalarcondev/<servicio>:latest`.
4. (Recomendado) **Settings → General → Default branch** → cambia a `main`, para que `main` y `master` no queden divididas.

### M2. Hacer públicas las imágenes

GitHub → tu perfil → **Packages** → para cada paquete (`gateway-service`, `auth-service`, `cursos-service`,
`pedidos-service`, `comprobantes-service`, `whatsapp-service`): **Package settings → Change visibility → Public**.
Así Azure y AWS pueden descargarlas sin contraseña. No contienen secretos: todo se configura con variables.

### M3. Crear el gateway en Azure Container Apps

1. Activa **Azure for Students** con tu correo UTP: <https://azure.microsoft.com/free/students>.
2. Portal → **Container Apps → Create**:
   - Resource group: `rg-cursos` (nuevo) · Name: `gateway-cursos` · Region: **Brazil South**
   - Container Apps environment: nuevo, tipo *Consumption only*
3. Pestaña **Container**:
   - Desmarca *Use quickstart image* · Image source: **Docker Hub or other registries** · Image type: **Public**
   - Registry login server: `ghcr.io` · Image and tag: `miguelalarcondev/gateway-service:latest`
   - CPU / memoria: **0.5 vCPU / 1 Gi**
   - Environment variables (ver abajo)
4. Pestaña **Ingress**: Enabled · *Accepting traffic from anywhere* · Ingress type HTTP · **Target port 8080**.
5. **Review + create**. Al terminar, en **Scale** pon *Min replicas* = **1** y *Max* = **1** (siempre encendido).
6. Copia la *Application Url* a la tabla.

Variables del gateway:

```
SPRING_PROFILES_ACTIVE=prod
JWT_SECRET=<compartido>
INTERNAL_API_KEY=<compartido>
AUTH_SERVICE_URL=<de Carlo>
CURSOS_SERVICE_URL=<de Dante>
PEDIDOS_SERVICE_URL=<de Jose>
WHATSAPP_SERVICE_URL=<de Jose>
COMPROBANTES_SERVICE_URL=<de Gean>
CORS_ALLOWED_ORIGINS=https://<sitio>.netlify.app
SECURITY_TRUSTED_PROXIES=10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,100.64.0.0/10
RATE_LIMIT_PER_MINUTE=120
AUTH_RATE_LIMIT_PER_MINUTE=10
BRUTE_FORCE_MAX_FAILURES=5
IP_BAN_MINUTES=15
GATEWAY_READ_TIMEOUT=90s
FRONTEND_DEV_URL=
```

`GATEWAY_READ_TIMEOUT=90s` le da margen a un servicio de Render que esté despertando.
Para cambiar una variable: Container App → **Containers → Edit and deploy → Environment variables → Create**.

Control de crédito: **Cost Management → Budgets** → crea un presupuesto de US$ 10/mes con alerta por correo.

Prueba: `curl https://<gateway>/actuator/health` debe responder `{"status":"UP"}`.

---

## 3. Jose — pedidos + whatsapp en AWS EC2

### J1. Crear la VM

1. Crea la cuenta en <https://aws.amazon.com/free> y elige el plan **Free**. Región **South America (São Paulo) sa-east-1**.
2. **EC2 → Launch instance**:
   - Name `cursos-pedidos` · AMI **Ubuntu Server 24.04 LTS**
   - Instance type: **t3.small** (2 GB). Si tu plan no la permite, usa `t3.micro` y crea el swap del paso J2.
   - Key pair: crea `cursos-key` (.pem) y guárdala
   - Network → Security group nuevo:
     - SSH 22 → **My IP**
     - HTTP 80 → Anywhere
     - HTTPS 443 → Anywhere
   - Storage: **20 GiB gp3**
3. **Elastic IPs → Allocate → Associate** con la instancia, para que la IP no cambie al reiniciar.
4. **Billing → Budgets**: crea un presupuesto de US$ 5/mes con alerta.

### J2. Instalar Docker y desplegar

```bash
ssh -i cursos-key.pem ubuntu@<IP-ELASTICA>

# Docker
curl -fsSL https://get.docker.com | sudo sh
sudo usermod -aG docker ubuntu && newgrp docker

# Swap de 2 GB (Java + Chromium)
sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile && sudo mkswap /swapfile && sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab

# Proyecto
git clone https://github.com/MiguelAlarconDev/DesarrolloWebIntegrado_Proyecto.git
cd DesarrolloWebIntegrado_Proyecto/deploy/aws
cp .env.example .env
nano .env
```

En `.env`:

- `PEDIDOS_HOST` y `WHATSAPP_HOST`: usa tu IP con guiones, por ejemplo `pedidos.54-12-34-56.sslip.io`.
  sslip.io resuelve ese nombre a tu IP, y así Caddy obtiene un certificado HTTPS gratis.
- Completa el resto: BD, secretos compartidos, URLs del equipo, Mercado Pago y correo.

Luego levanta los servicios:

```bash
docker compose up -d
docker compose logs -f whatsapp-service     # aparece un QR en la consola
```

**Vincular WhatsApp:** en el teléfono del negocio, WhatsApp → Dispositivos vinculados → Vincular → escanea el QR.
La sesión queda guardada en el volumen `whatsapp-data`, así que no se pierde al reiniciar.

Pruebas (desde tu PC):

```bash
curl https://pedidos.<ip>.sslip.io/actuator/health       # {"status":"UP"}
curl https://whatsapp.<ip>.sslip.io/health
curl -X POST https://whatsapp.<ip>.sslip.io/api/whatsapp/send   # debe responder 401 (sin clave interna)
```

Para actualizar tras un nuevo merge en `main`: `docker compose pull && docker compose up -d`.

Si las imágenes de ghcr.io aún no son públicas, puedes construirlas en la VM (más lento):
`docker build -f pedidos-service/Dockerfile -t ghcr.io/miguelalarcondev/pedidos-service:latest .` desde la raíz del repo,
y lo mismo con `-f whatsapp-service/Dockerfile ... whatsapp-service`.

### J3. Mercado Pago (cuando el gateway y Netlify existan)

En `deploy/aws/.env`:

```
MERCADOPAGO_BACK_URL=https://<sitio>.netlify.app/checkout
MERCADOPAGO_NOTIFICATION_URL=https://<gateway>/api/pedidos/webhook
```

En el panel de Mercado Pago → Tus integraciones → Webhooks: URL `https://<gateway>/api/pedidos/webhook`, evento *Pagos*.
Copia la clave secreta a `MERCADOPAGO_WEBHOOK_SECRET` y aplica los cambios con `docker compose up -d`.

---

## 4. Carlo — auth-service en Render

### R1. Crear el servicio

1. Crea la cuenta en <https://render.com> con GitHub (no pide tarjeta).
2. **New → Web Service**:
   - Source: *Public Git Repository* → `https://github.com/MiguelAlarconDev/DesarrolloWebIntegrado_Proyecto` · Branch `main`
   - Language: **Docker**
   - Root Directory: *(vacío)* · **Dockerfile Path:** `auth-service/Dockerfile` · **Docker Build Context Directory:** `.`
   - Region: **Ohio** (o la más cercana) · Instance Type: **Free**
3. **Advanced → Health Check Path:** `/actuator/health`

### R2. Variables

Las comunes (1.3, con BD), más:

```
JAVA_OPTS=-Xmx300m -XX:MaxMetaspaceSize=128m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xss512k
WHATSAPP_SERVICE_URL=<de Jose>
SPRING_MAIL_HOST=smtp.gmail.com
SPRING_MAIL_PORT=587
SPRING_MAIL_USERNAME=<correo>
SPRING_MAIL_PASSWORD=<contraseña de aplicación NUEVA>
```

No definas `PORT`: Render lo asigna y el servicio lo lee solo. `JAVA_OPTS` evita que Java pase de los 512 MB del plan gratuito.

### R3. Deploy y prueba

Pulsa **Create Web Service**. El primer build tarda de 5 a 10 minutos.
Prueba con `curl https://<auth>.onrender.com/actuator/health` y pega la URL en la tabla.

### R4. Auto-deploy

Viene activado: cada merge a `main` redespliega el servicio.

### R5. Mantenerlo despierto (obligatorio)

En <https://cron-job.org> (gratis): **Create cronjob** → URL `https://<auth>.onrender.com/actuator/health` → cada **10 minutos**.
Un solo servicio encendido todo el mes usa unas 720 h, dentro de las 750 h gratuitas de tu cuenta.

---

## 5. Dante — cursos-service en Render

Sigue los mismos pasos R1 a R5 que Carlo, con **tu propia cuenta de Render**, y cambia:

- **Dockerfile Path:** `cursos-service/Dockerfile` (Build Context `.`)
- Variables: las comunes (1.3, con BD), `JAVA_OPTS` igual que Carlo, y además:

```
AUTH_SERVICE_URL=<de Carlo>
PEDIDOS_SERVICE_URL=<de Jose>
SUPABASE_URL=https://<ref-proyecto>.supabase.co
SUPABASE_SERVICE_ROLE_KEY=<clave service_role: pídesela a Gean por privado>
SUPABASE_STORAGE_BUCKET=aula-materiales
CERTIFICADOS_URL_VERIFICACION=https://<sitio>.netlify.app/verificar-certificado
```

Cuando Gean tenga la URL de Netlify, actualiza `CERTIFICADOS_URL_VERIFICACION`. Esa URL queda impresa en cada PDF de certificado.

Configura también el cron-job de 10 minutos (R5) con tu URL.

---

## 6. Gean — base de datos, comprobantes y frontend

### G1. Base de datos en Supabase

En el proyecto Supabase que ya usa el equipo → **SQL Editor**, ejecuta los scripts de la carpeta `database/` **en este orden**,
uno por uno:

| # | Archivo | ¿Si la BD ya existía? |
| --- | --- | --- |
| 1 | `schema_local.sql` | Ya aplicado: omitir |
| 2 | `migracion_aula_virtual_fase_a.sql` | Omitir si ya existe la tabla de materiales |
| 3 | `migracion_aula_virtual_e2.sql` | Omitir si ya existen tareas/entregas |
| 4 | `migracion_notas_asistencias.sql` | Idempotente: ejecutar |
| 5 | `migracion_seguridad_cuentas.sql` | Idempotente: ejecutar |
| 6 | `migracion_passwords_bcrypt.sql` | Ejecutar si las contraseñas aún no están en BCrypt |
| 7 | `migracion_certificaciones_fase_2.sql` | **Nueva. Una sola vez** (no es idempotente) |
| 8 | `migracion_certificaciones_fase_3.sql` | **Nueva. Una sola vez**, después de la 7 |

Si la 7 o la 8 fallan con "already exists", ya estaban aplicadas: no las repitas.

En **Storage**, crea el bucket `aula-materiales` como **privado**, si no existe.

Envía por privado a Dante la *service_role key* (Project Settings → API). A Carlo, Dante y Jose, envíales los datos
de conexión del **Session pooler** (Project Settings → Database → Connection string → *Session pooler*, puerto 5432).

### G2. comprobantes-service en Railway

1. Crea la cuenta en <https://railway.com> con GitHub (no pide tarjeta).
2. **New Project → Deploy from GitHub repo** → `DesarrolloWebIntegrado_Proyecto`.
3. En el servicio → **Settings**:
   - **Root Directory:** `comprobantes-service` (usa su Dockerfile) · Branch `main`
   - **Networking → Generate Domain** (puerto que pida: **8084**)
4. **Variables:**
   ```
   INTERNAL_API_KEY=<compartido>
   SMTP_HOST=smtp.gmail.com
   SMTP_PORT=587
   SMTP_USERNAME=<correo>
   SMTP_PASSWORD=<contraseña de aplicación NUEVA>
   SMTP_FROM=<correo>
   ```
5. Prueba con `curl https://<comprobantes>.up.railway.app/health` y pega la URL en la tabla.

No le pongas cron-job: es mejor que Railway lo duerma para no gastar el crédito de US$ 1/mes. pedidos-service espera
hasta 30 s, suficiente para que despierte.

> Si pasan los 30 días de prueba y el crédito se agota, el servicio se detiene hasta el mes siguiente. En ese caso se puede mover
> a la VM de Jose: agrega `comprobantes-service` en `deploy/aws/docker-compose.yml`.

### G3. Frontend en Netlify

1. Crea la cuenta en <https://app.netlify.com> con GitHub.
2. **Add new project → Import an existing project → GitHub** → `DesarrolloWebIntegrado_Proyecto` · Branch `main`.
3. **Base directory:** `frontend`. El resto (build, carpeta `dist/frontend/browser`, Node 22) ya lo define `frontend/netlify.toml`.
4. **Environment variables:** `API_URL = https://<gateway>/api`
5. **Deploy**. En **Site configuration → Change site name** elige algo como `dwi-cursos` y pega la URL en la tabla.
6. Avisa a Miguel (CORS), Jose (Mercado Pago) y Dante (certificados) para que pongan la URL de Netlify en sus variables.

`API_URL` se lee al ejecutar, desde `config.js`. Si cambia la URL del gateway, basta con editar la variable y pulsar
**Deploys → Trigger deploy**.

---

## 7. Diagrama final

```mermaid
flowchart LR
    U[Navegador] -->|HTTPS| N[Frontend<br/>Netlify · Gean]
    U -->|HTTPS /api| G[gateway<br/>Azure · Miguel]
    MP[Mercado Pago] -->|webhook| G
    G --> A[auth<br/>Render · Carlo]
    G --> C[cursos<br/>Render · Dante]
    G --> P[pedidos<br/>AWS · Jose]
    G -->|ADMIN| W[whatsapp<br/>AWS · Jose]
    A -->|OTP 2FA| W
    P --> A
    P --> C
    P --> CO[comprobantes<br/>Railway · Gean]
    C --> A
    C --> P
    A & C & P --> DB[(Supabase<br/>Gean)]
```

---

## 8. Lista de verificación final (todos)

- [ ] `https://<gateway>/actuator/health` → `UP`, y lo mismo para cada servicio
- [ ] El sitio de Netlify carga el catálogo de cursos (sin errores de CORS en la consola del navegador, F12)
- [ ] Registro e inicio de sesión de un estudiante; el código 2FA llega por WhatsApp
- [ ] Compra de prueba con tarjeta de prueba de Mercado Pago; el pedido pasa a PAGADO y llega el comprobante por correo
- [ ] El estudiante entra al aula virtual del curso comprado
- [ ] Un ADMIN emite un certificado; el estudiante lo descarga en *Mis Certificados Académicos*
- [ ] `https://<sitio>.netlify.app/verificar-certificado?codigo=...` verifica el certificado **sin iniciar sesión**
- [ ] La contraseña `123456` de los usuarios semilla se cambió para admin y docentes (panel ADMIN → Usuarios)
- [ ] `OTP_LOG_IF_WHATSAPP_DOWN` **no** está definido en ningún servidor
- [ ] Las credenciales filtradas (1.1) fueron rotadas
- [ ] Hay alertas de presupuesto en Azure y AWS

## 9. Problemas frecuentes

| Síntoma | Causa probable | Solución |
| --- | --- | --- |
| El navegador muestra error de CORS | `CORS_ALLOWED_ORIGINS` no coincide exactamente con la URL de Netlify | Miguel la corrige (con `https://` y sin `/` al final) |
| 401 en todo después de iniciar sesión | `JWT_SECRET` distinto en algún servicio | Copiar el mismo valor en los 4 servicios Java |
| 401 "Acceso solo a través del gateway" en comprobantes/whatsapp | `INTERNAL_API_KEY` distinta | Usar la misma en todos |
| El primer login tarda o falla | auth o cursos en Render estaban dormidos | Revisar el cron-job de 10 min (R5) |
| Render: "Out of memory" | Falta `JAVA_OPTS` | Agregar el `JAVA_OPTS` de R2 |
| Error de conexiones a la BD ("too many clients") | Pool muy grande | `DB_POOL_SIZE=2` en auth, cursos y pedidos |
| El PDF del certificado apunta a localhost | Falta `CERTIFICADOS_URL_VERIFICACION` | Dante la configura con la URL de Netlify |
| WhatsApp pide QR otra vez | Se borró el volumen | No ejecutar `docker compose down -v`; volver a escanear |
| Netlify: "Node version" en el build | Versión antigua en la configuración | El `netlify.toml` ya usa Node 22; no la sobrescriban en el panel |
