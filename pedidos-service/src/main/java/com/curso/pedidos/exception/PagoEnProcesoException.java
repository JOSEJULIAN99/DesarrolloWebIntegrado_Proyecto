package com.curso.pedidos.exception;

/**
 * Mercado Pago tiene un pago del pedido aun en proceso (pending / in_process / authorized).
 * No se permite iniciar otro cobro hasta conocer su resultado. Se responde 409 (Conflict).
 */
public class PagoEnProcesoException extends IllegalStateException {
    public PagoEnProcesoException(String message) { super(message); }
}
