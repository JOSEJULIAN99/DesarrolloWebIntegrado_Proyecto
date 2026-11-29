import base64
import io
import hashlib
import logging
import urllib.error
import urllib.request
import json
import os
import smtplib
from datetime import datetime
from decimal import Decimal
from email.message import EmailMessage
from pathlib import Path
from uuid import UUID

import hmac

from fastapi import Depends, FastAPI, Header, HTTPException
from fastapi.responses import FileResponse
from pydantic import BaseModel, EmailStr, Field, model_validator
from reportlab.lib import colors
from reportlab.lib.pagesizes import A4
from reportlab.lib.styles import getSampleStyleSheet
from reportlab.lib.units import mm
from reportlab.platypus import Paragraph, SimpleDocTemplate, Spacer, Table, TableStyle


class ComprobanteRequest(BaseModel):
    pedidoId: UUID
    codigoOrden: str = Field(min_length=3, max_length=30)
    estudiante: str = Field(min_length=2, max_length=200)
    correo: EmailStr
    curso: str = Field(min_length=2, max_length=250)
    monto: Decimal = Field(gt=0, decimal_places=2)
    tipoComprobante: str = "BOLETA"
    rucCliente: str | None = None
    razonSocial: str | None = None
    # Optional enrollment data preserves the former Java confirmation email.
    horario: str | None = None
    modalidad: str | None = None
    enlaceClase: str | None = None
    direccionClase: str | None = None
    aula: str | None = None

    @model_validator(mode="after")
    def validar_factura(self):
        self.tipoComprobante = self.tipoComprobante.upper()
        if self.tipoComprobante not in {"BOLETA", "FACTURA"}:
            raise ValueError("tipoComprobante debe ser BOLETA o FACTURA")
        if self.tipoComprobante == "FACTURA":
            if not self.rucCliente or len(self.rucCliente) != 11 or not self.rucCliente.isdigit():
                raise ValueError("Para FACTURA se requiere un RUC de 11 digitos")
            if not self.razonSocial:
                raise ValueError("Para FACTURA se requiere la razon social")
        return self


class ComprobanteResponse(BaseModel):
    success: bool
    pedidoId: UUID
    estado: str
    archivo: str
    destinatario: EmailStr
    mensaje: str


app = FastAPI(
    title="Comprobantes Service",
    version="1.0.0",
    description="Generacion y envio de constancias de pago para la POC de cursos.",
)

OUTPUT_DIR = Path(os.getenv("PDF_OUTPUT_DIR", "generated"))
INTERNAL_API_KEY = os.getenv("INTERNAL_API_KEY", "")


def require_internal_key(x_internal_key: str | None = Header(default=None)) -> None:
    """Solo otros microservicios (con X-Internal-Key) pueden usar este servicio."""
    if not INTERNAL_API_KEY:
        return
    if not x_internal_key or not hmac.compare_digest(x_internal_key, INTERNAL_API_KEY):
        raise HTTPException(status_code=401, detail="Acceso solo a traves del gateway")


def generar_pdf(datos: ComprobanteRequest, destino: Path) -> None:
    buffer = io.BytesIO()
    doc = SimpleDocTemplate(
        buffer,
        pagesize=A4,
        rightMargin=20 * mm,
        leftMargin=20 * mm,
        topMargin=20 * mm,
        bottomMargin=20 * mm,
    )
    styles = getSampleStyleSheet()
    subtotal = (datos.monto / Decimal("1.18")).quantize(Decimal("0.01"))
    igv = (datos.monto - subtotal).quantize(Decimal("0.01"))

    contenido = [
        Paragraph("PLATAFORMA DE CURSOS", styles["Title"]),
        Paragraph("Constancia demostrativa de pago - POC", styles["Heading2"]),
        Spacer(1, 8 * mm),
    ]

    filas = [
        ["Tipo", datos.tipoComprobante],
        ["Orden", datos.codigoOrden],
        ["Pedido", str(datos.pedidoId)],
        ["Fecha de emision", datetime.now().strftime("%d/%m/%Y %H:%M:%S")],
        ["Estudiante", datos.estudiante],
        ["Correo", str(datos.correo)],
        ["Curso", datos.curso],
    ]
    if datos.tipoComprobante == "FACTURA":
        filas.extend([
            ["RUC", datos.rucCliente or ""],
            ["Razon social", datos.razonSocial or ""],
        ])
    filas.extend([
        ["Subtotal", f"S/ {subtotal:.2f}"],
        ["IGV (18%)", f"S/ {igv:.2f}"],
        ["Total", f"S/ {datos.monto:.2f}"],
    ])

    tabla = Table(filas, colWidths=[45 * mm, 115 * mm])
    tabla.setStyle(TableStyle([
        ("BACKGROUND", (0, 0), (0, -1), colors.HexColor("#EEEEEE")),
        ("TEXTCOLOR", (0, 0), (-1, -1), colors.HexColor("#222222")),
        ("GRID", (0, 0), (-1, -1), 0.5, colors.HexColor("#BBBBBB")),
        ("FONTNAME", (0, 0), (0, -1), "Helvetica-Bold"),
        ("VALIGN", (0, 0), (-1, -1), "TOP"),
        ("PADDING", (0, 0), (-1, -1), 7),
    ]))
    contenido.extend([
        tabla,
        Spacer(1, 10 * mm),
        Paragraph(
            "Documento generado con fines academicos. No es un comprobante electronico validado por SUNAT.",
            styles["Italic"],
        ),
    ])
    doc.build(contenido)
    destino.write_bytes(buffer.getvalue())


logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s: %(message)s")
log = logging.getLogger("comprobantes")

BREVO_API_URL = os.getenv("BREVO_API_URL", "https://api.brevo.com/v3/smtp/email")


class EnvioRechazado(RuntimeError):
    """El proveedor rechazo el correo con certeza: no se envio y se puede reintentar."""


def asunto_correo(datos: ComprobanteRequest) -> str:
    return f"Constancia de pago {datos.codigoOrden}"


def cuerpo_correo(datos: ComprobanteRequest) -> str:
    return (
        f"Hola {datos.estudiante},\n\n"
        f"Adjuntamos la constancia demostrativa de tu matricula en {datos.curso}.\n"
        f"Orden: {datos.codigoOrden}\nTotal: S/ {datos.monto:.2f}\n\n"
        f"Horario: {datos.horario or 'Por confirmar'}\n"
        f"Modalidad: {datos.modalidad or 'Por confirmar'}\n"
        + (f"Sede: {datos.direccionClase or 'Por confirmar'} - Aula: {datos.aula or 'Por confirmar'}\n"
           if datos.modalidad == "PRESENCIAL" else f"Enlace de clase: {datos.enlaceClase or 'Por confirmar'}\n")
        + "Este documento se genero como parte de una POC academica; no esta validado por SUNAT."
    )


def enviar_correo(datos: ComprobanteRequest, pdf_path: Path) -> None:
    # Railway (plan Hobby) bloquea SMTP saliente: con BREVO_API_KEY se envia por HTTPS.
    if os.getenv("BREVO_API_KEY", "").strip():
        enviar_correo_brevo(datos, pdf_path)
    else:
        enviar_correo_smtp(datos, pdf_path)


def enviar_correo_brevo(datos: ComprobanteRequest, pdf_path: Path) -> None:
    api_key = os.getenv("BREVO_API_KEY", "").strip()
    remitente = (os.getenv("BREVO_SENDER_EMAIL") or os.getenv("SMTP_FROM") or "").strip()
    nombre = os.getenv("BREVO_SENDER_NAME", "Plataforma de Cursos").strip() or "Plataforma de Cursos"
    if not remitente:
        raise EnvioRechazado("Falta BREVO_SENDER_EMAIL")

    payload = {
        "sender": {"name": nombre, "email": remitente},
        "to": [{"email": str(datos.correo), "name": datos.estudiante}],
        "subject": asunto_correo(datos),
        "textContent": cuerpo_correo(datos),
        "attachment": [{
            "name": pdf_path.name,
            "content": base64.b64encode(pdf_path.read_bytes()).decode("ascii"),
        }],
    }
    peticion = urllib.request.Request(
        BREVO_API_URL,
        data=json.dumps(payload).encode("utf-8"),
        method="POST",
        headers={"api-key": api_key, "accept": "application/json", "content-type": "application/json"},
    )
    try:
        with urllib.request.urlopen(peticion, timeout=20) as respuesta:
            cuerpo = respuesta.read(500).decode("utf-8", "replace")
            log.info("[BREVO] Correo de la orden %s aceptado: %s", datos.codigoOrden, cuerpo)
    except urllib.error.HTTPError as error:
        detalle = error.read(500).decode("utf-8", "replace").replace(api_key, "***")
        log.error("[BREVO] HTTP %s al enviar la orden %s: %s", error.code, datos.codigoOrden, detalle)
        if 400 <= error.code < 500:
            # 4xx: Brevo no acepto el mensaje (clave, remitente sin verificar, IP no autorizada...).
            raise EnvioRechazado(f"Brevo rechazo el envio (HTTP {error.code})") from None
        raise RuntimeError(f"Brevo respondio HTTP {error.code}") from None
    except urllib.error.URLError as error:
        # Sin respuesta: el resultado es incierto y no se reintenta automaticamente.
        log.error("[BREVO] Sin respuesta al enviar la orden %s: %s", datos.codigoOrden, error.reason)
        raise RuntimeError("Brevo no respondio") from None


def enviar_correo_smtp(datos: ComprobanteRequest, pdf_path: Path) -> None:
    host = os.getenv("SMTP_HOST")
    port = int(os.getenv("SMTP_PORT", "587"))
    username = os.getenv("SMTP_USERNAME")
    password = os.getenv("SMTP_PASSWORD")
    remitente = os.getenv("SMTP_FROM", username or "")

    if not host or not username or not password or not remitente:
        raise EnvioRechazado("Configuracion de correo incompleta")

    mensaje = EmailMessage()
    mensaje["Subject"] = asunto_correo(datos)
    mensaje["From"] = remitente
    mensaje["To"] = str(datos.correo)
    mensaje.set_content(cuerpo_correo(datos))
    mensaje.add_attachment(
        pdf_path.read_bytes(),
        maintype="application",
        subtype="pdf",
        filename=pdf_path.name,
    )

    with smtplib.SMTP(host, port, timeout=20) as servidor:
        servidor.ehlo()
        servidor.starttls()
        servidor.ehlo()
        servidor.login(username, password)
        servidor.send_message(mensaje)


@app.get("/health")
def health():
    return {"status": "UP", "service": "comprobantes-service"}


@app.post("/api/comprobantes/enviar", response_model=ComprobanteResponse, dependencies=[Depends(require_internal_key)])
def crear_y_enviar_comprobante(datos: ComprobanteRequest):
    OUTPUT_DIR.mkdir(parents=True, exist_ok=True)
    nombre_archivo = f"comprobante-{datos.pedidoId}.pdf"
    pdf_path = OUTPUT_DIR / nombre_archivo
    # Durable at-most-once dispatch. Never resend after an ambiguous SMTP outcome.
    # Exclusive creation also serializes concurrent requests across workers.
    state_path = OUTPUT_DIR / f"comprobante-{datos.pedidoId}.json"
    fingerprint = hashlib.sha256(datos.model_dump_json().encode()).hexdigest()
    try:
        with state_path.open("x", encoding="utf-8") as state:
            json.dump({"fingerprint": fingerprint, "estado": "EN_PROCESO"}, state)
            state.flush()
            os.fsync(state.fileno())
    except FileExistsError:
        try:
            previous = json.loads(state_path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            raise HTTPException(status_code=409, detail="Operacion en proceso o pendiente de conciliacion")
        if previous.get("fingerprint") != fingerprint:
            raise HTTPException(status_code=409, detail="El pedido ya tiene un comprobante con otros datos")
        if previous.get("estado") == "ENVIADO":
            return ComprobanteResponse(**previous["response"])
        raise HTTPException(status_code=409, detail="Envio pendiente de conciliacion; no se reenviara automaticamente")
    try:
        if pdf_path.exists():
            raise HTTPException(status_code=409, detail="PDF anterior sin estado de envio; requiere conciliacion")
        generar_pdf(datos, pdf_path)
        enviar_correo(datos, pdf_path)
    except EnvioRechazado as error:
        # Rechazo seguro (no se envio nada): se libera el pedido para reintentar luego.
        log.error("[COMPROBANTES] Correo de la orden %s no enviado: %s", datos.codigoOrden, error)
        pdf_path.unlink(missing_ok=True)
        state_path.unlink(missing_ok=True)
        raise HTTPException(status_code=502, detail="No se pudo enviar el comprobante; puede reintentarse") from None
    except (OSError, RuntimeError, ValueError, smtplib.SMTPException):
        # Preserve EN_PROCESO: SMTP may have accepted the message before a timeout.
        raise HTTPException(status_code=502, detail="No se pudo confirmar el envio del comprobante; requiere conciliacion") from None

    response = ComprobanteResponse(
        success=True,
        pedidoId=datos.pedidoId,
        estado="ENVIADO",
        archivo=nombre_archivo,
        destinatario=datos.correo,
        mensaje="PDF generado y correo enviado correctamente",
    )
    completed = state_path.with_suffix(".tmp")
    with completed.open("w", encoding="utf-8") as state:
        json.dump({"fingerprint": fingerprint, "estado": "ENVIADO",
                   "response": response.model_dump(mode="json")}, state)
        state.flush()
        os.fsync(state.fileno())
    completed.replace(state_path)
    return response


@app.get("/api/comprobantes/{pedido_id}/descargar", dependencies=[Depends(require_internal_key)])
@app.get("/api/comprobantes/descargar/{pedido_id}", include_in_schema=False, dependencies=[Depends(require_internal_key)])
def descargar_comprobante(pedido_id: UUID):
    pdf_path = OUTPUT_DIR / f"comprobante-{pedido_id}.pdf"
    if not pdf_path.exists():
        raise HTTPException(status_code=404, detail="Comprobante no encontrado")
    return FileResponse(pdf_path, media_type="application/pdf", filename=pdf_path.name)


class CertificadoRequest(BaseModel):
    """Datos verificados por pedidos-service (pedido pagado + curso aprobado)."""
    pedidoId: UUID
    codigoCertificado: str = Field(min_length=6, max_length=40, pattern=r"^[A-Z0-9-]+$")
    estudiante: str = Field(min_length=2, max_length=200)
    dni: str = Field(min_length=8, max_length=15, pattern=r"^[0-9A-Za-z]+$")
    curso: str = Field(min_length=2, max_length=250)
    modalidad: str = Field(min_length=3, max_length=20)
    docente: str = Field(min_length=2, max_length=200)
    promedio: Decimal = Field(ge=0, le=20, decimal_places=2)
    fecha: str = Field(min_length=8, max_length=20)


def generar_certificado_pdf(datos: CertificadoRequest) -> bytes:
    from xml.sax.saxutils import escape

    buffer = io.BytesIO()
    doc = SimpleDocTemplate(buffer, pagesize=A4, rightMargin=20 * mm, leftMargin=20 * mm,
                            topMargin=20 * mm, bottomMargin=20 * mm)
    styles = getSampleStyleSheet()
    contenido = [
        Paragraph("GESTIÓN DE CURSOS", styles["Title"]),
        Paragraph("CERTIFICADO DE APROBACIÓN", styles["Heading2"]),
        Spacer(1, 8 * mm),
        # escape(): los nombres no pueden inyectar etiquetas de formato en el PDF
        Paragraph(
            f"Se otorga el presente certificado a <b>{escape(datos.estudiante)}</b> "
            f"(DNI <b>{escape(datos.dni)}</b>) por haber aprobado el curso:",
            styles["Normal"],
        ),
        Spacer(1, 6 * mm),
    ]
    filas = [
        ["Código de certificado", datos.codigoCertificado],
        ["Curso", datos.curso],
        ["Modalidad", datos.modalidad],
        ["Docente", datos.docente],
        ["Promedio final", f"{datos.promedio:.2f} / 20"],
        ["Fecha de emisión", datos.fecha],
    ]
    tabla = Table(filas, colWidths=[50 * mm, 110 * mm])
    tabla.setStyle(TableStyle([
        ("BACKGROUND", (0, 0), (0, -1), colors.HexColor("#EEEEEE")),
        ("GRID", (0, 0), (-1, -1), 0.5, colors.HexColor("#BBBBBB")),
        ("FONTNAME", (0, 0), (0, -1), "Helvetica-Bold"),
        ("VALIGN", (0, 0), (-1, -1), "TOP"),
        ("PADDING", (0, 0), (-1, -1), 8),
    ]))
    contenido.extend([
        tabla,
        Spacer(1, 10 * mm),
        Paragraph("Emitido por la plataforma a partir del registro de matrícula y notas del curso.", styles["Italic"]),
    ])
    doc.build(contenido)
    return buffer.getvalue()


@app.post("/api/comprobantes/certificado", dependencies=[Depends(require_internal_key)])
def crear_certificado(datos: CertificadoRequest):
    """Solo interno: pedidos-service verifica pago y aprobación antes de llamar."""
    from fastapi.responses import Response

    pdf = generar_certificado_pdf(datos)
    return Response(content=pdf, media_type="application/pdf",
                    headers={"Content-Disposition": f'attachment; filename="Certificado_{datos.codigoCertificado}.pdf"'})
