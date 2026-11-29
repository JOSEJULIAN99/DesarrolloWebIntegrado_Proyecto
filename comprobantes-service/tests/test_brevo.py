import io
import json
import tempfile
import unittest
import urllib.error
from pathlib import Path
from unittest.mock import patch
from uuid import uuid4

from fastapi import HTTPException
from app import main


class _Respuesta:
    def __init__(self, cuerpo=b'{"messageId":"<abc@brevo>"}'):
        self.cuerpo = cuerpo

    def read(self, n=-1):
        return self.cuerpo

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False


def _error_http(codigo, cuerpo):
    return urllib.error.HTTPError(main.BREVO_API_URL, codigo, "error", {}, io.BytesIO(cuerpo))


class BrevoTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        for objetivo in (patch.object(main, "OUTPUT_DIR", Path(self.directory.name)),
                         patch.dict("os.environ", {"BREVO_API_KEY": "xkeysib-secreta",
                                                   "BREVO_SENDER_EMAIL": "remitente@example.com"})):
            objetivo.start()
            self.addCleanup(objetivo.stop)
        self.request = main.ComprobanteRequest(
            pedidoId=uuid4(), codigoOrden="ORD-BREVO", estudiante="Alumno Prueba",
            correo="alumno@example.com", curso="Curso de prueba", monto="70.00")

    def test_envia_pdf_adjunto_por_https_con_la_api_key(self):
        with patch("urllib.request.urlopen", return_value=_Respuesta()) as urlopen:
            respuesta = main.crear_y_enviar_comprobante(self.request)
        self.assertEqual(respuesta.estado, "ENVIADO")
        peticion = urlopen.call_args.args[0]
        self.assertEqual(peticion.full_url, "https://api.brevo.com/v3/smtp/email")
        self.assertEqual(peticion.get_header("Api-key"), "xkeysib-secreta")
        cuerpo = json.loads(peticion.data)
        self.assertEqual(cuerpo["sender"]["email"], "remitente@example.com")
        self.assertEqual(cuerpo["to"][0]["email"], "alumno@example.com")
        self.assertIn("ORD-BREVO", cuerpo["subject"])
        import base64
        self.assertTrue(base64.b64decode(cuerpo["attachment"][0]["content"]).startswith(b"%PDF"))

    def test_rechazo_4xx_libera_el_pedido_para_reintentar(self):
        error = _error_http(401, b'{"message":"unrecognised IP address","code":"unauthorized"}')
        with patch("urllib.request.urlopen", side_effect=error):
            with self.assertLogs("comprobantes", "ERROR") as logs, self.assertRaises(HTTPException) as fallo:
                main.crear_y_enviar_comprobante(self.request)
        self.assertEqual(fallo.exception.status_code, 502)
        self.assertIn("unrecognised IP", "\n".join(logs.output))
        self.assertNotIn("xkeysib-secreta", "\n".join(logs.output))
        with patch("urllib.request.urlopen", return_value=_Respuesta()):
            self.assertEqual(main.crear_y_enviar_comprobante(self.request).estado, "ENVIADO")

    def test_sin_respuesta_queda_pendiente_de_conciliacion(self):
        with patch("urllib.request.urlopen", side_effect=urllib.error.URLError("timed out")) as urlopen:
            with self.assertLogs("comprobantes", "ERROR"), self.assertRaises(HTTPException) as fallo:
                main.crear_y_enviar_comprobante(self.request)
            self.assertEqual(fallo.exception.status_code, 502)
            with self.assertRaises(HTTPException) as reintento:
                main.crear_y_enviar_comprobante(self.request)
        self.assertEqual(reintento.exception.status_code, 409)
        urlopen.assert_called_once()

    def test_sin_api_key_usa_smtp(self):
        with patch.dict("os.environ", {"BREVO_API_KEY": ""}), \
                patch.object(main, "enviar_correo_smtp") as smtp, patch("urllib.request.urlopen") as urlopen:
            main.crear_y_enviar_comprobante(self.request)
        smtp.assert_called_once()
        urlopen.assert_not_called()


if __name__ == "__main__":
    unittest.main()
