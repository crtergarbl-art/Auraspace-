package com.auraspace.app.mcp

import android.util.Base64
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Minimal RFC 6455 WebSocket frame codec for local/opt-in LAN controller connections.
 */
object WebSocketCodec {
    const val OP_TEXT = 0x1
    const val OP_BINARY = 0x2
    const val OP_CLOSE = 0x8
    const val OP_PING = 0x9
    const val OP_PONG = 0xA

    private const val WS_MAGIC_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    private const val MAX_FRAME_BYTES = 1024 * 1024

    data class WebSocketFrame(
        val opcode: Int,
        val payload: ByteArray
    ) {
        fun textUtf8(): String = String(payload, StandardCharsets.UTF_8)
    }

    fun computeAcceptKey(secWebSocketKey: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest((secWebSocketKey.trim() + WS_MAGIC_GUID).toByteArray(StandardCharsets.UTF_8))
        return Base64.encodeToString(digest, Base64.NO_WRAP)
    }

    fun readFrame(input: InputStream): WebSocketFrame? {
        val b0 = input.read()
        if (b0 < 0) return null
        val b1 = input.read()
        if (b1 < 0) return null

        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var length = (b1 and 0x7F).toLong()

        when (length) {
            126L -> {
                val h = input.read()
                val l = input.read()
                if (h < 0 || l < 0) return null
                length = ((h shl 8) or l).toLong()
            }
            127L -> {
                var acc = 0L
                repeat(8) {
                    val v = input.read()
                    if (v < 0) return null
                    acc = (acc shl 8) or v.toLong()
                }
                length = acc
            }
        }
        if (length < 0 || length > MAX_FRAME_BYTES) return null

        val maskKey = if (masked) {
            val mk = ByteArray(4)
            if (!readFully(input, mk)) return null
            mk
        } else null

        val payload = ByteArray(length.toInt())
        if (payload.isNotEmpty() && !readFully(input, payload)) return null

        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }
        return WebSocketFrame(opcode = opcode, payload = payload)
    }

    fun writeTextFrame(out: OutputStream, text: String) {
        writeFrame(out, OP_TEXT, text.toByteArray(StandardCharsets.UTF_8))
    }

    fun writePongFrame(out: OutputStream, payload: ByteArray) {
        writeFrame(out, OP_PONG, payload)
    }

    fun writeCloseFrame(out: OutputStream) {
        writeFrame(out, OP_CLOSE, ByteArray(0))
    }

    private fun writeFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
        val len = payload.size
        val header = when {
            len <= 125 -> byteArrayOf(
                (0x80 or (opcode and 0x0F)).toByte(),
                len.toByte()
            )
            len <= 65_535 -> byteArrayOf(
                (0x80 or (opcode and 0x0F)).toByte(),
                126.toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte()
            )
            else -> byteArrayOf(
                (0x80 or (opcode and 0x0F)).toByte(),
                127.toByte(),
                0, 0, 0, 0,
                ((len ushr 24) and 0xFF).toByte(),
                ((len ushr 16) and 0xFF).toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte()
            )
        }
        synchronized(out) {
            out.write(header)
            if (payload.isNotEmpty()) out.write(payload)
            out.flush()
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val n = input.read(buffer, offset, buffer.size - offset)
            if (n < 0) return false
            offset += n
        }
        return true
    }
}
