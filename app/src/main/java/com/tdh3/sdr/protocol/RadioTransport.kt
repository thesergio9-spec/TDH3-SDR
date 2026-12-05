package com.tdh3.sdr.protocol

interface RadioTransport {
    val isConnected: Boolean
    val label: String

    suspend fun connect(): Result<Unit>
    suspend fun disconnect()

    /**
     * Envía un comando de 7 bytes y lee la respuesta alineada sobre cabecera [0x53, expectedCmd]
     * (o [0x53, 0xEE, cmd] si el firmware rechaza el comando).
     */
    suspend fun exchange(tx: ByteArray, expectedRxLen: Int, timeoutMs: Long = 450L): ByteArray
}
