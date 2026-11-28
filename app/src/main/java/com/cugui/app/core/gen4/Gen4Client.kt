package com.cugui.app.core.gen4

import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.core.protocol.ChameleonProtocol

data class Gen4Config(
    val bytes: ByteArray
) {
    val protocol: Int get() = bytes[0].toInt() and 0xFF
    val uidLength: Int get() = when (bytes[1].toInt() and 0xFF) {
        0 -> 4
        1 -> 7
        2 -> 10
        else -> 0
    }
    val password: ByteArray get() = bytes.copyOfRange(2, 6)
    val shadowMode: Int get() = bytes[6].toInt() and 0xFF
    val ats: ByteArray get() = bytes.copyOfRange(8, 8 + (bytes[7].toInt() and 0xFF).coerceAtMost(16))
    val atqa: ByteArray get() = byteArrayOf(bytes[25], bytes[24])
    val sak: Int get() = bytes[26].toInt() and 0xFF
    val ultralightMode: Int get() = bytes[27].toInt() and 0xFF
    val maxBlock: Int get() = bytes[28].toInt() and 0xFF
    val block0Mode: Int get() = bytes[29].toInt() and 0xFF
}

class Gen4Client(
    private val protocol: ChameleonProtocol,
    initialPassword: ByteArray
) {
    private var password = initialPassword.copyOf()

    private suspend fun cmd(opcode: Int, data: ByteArray = ByteArray(0)): ByteArray {
        val raw = byteArrayOf(0xCF.toByte(), *password, opcode.toByte(), *data)
        return protocol.send14ARaw(raw, keepRfField = true, checkResponseCrc = false)
    }

    private fun checkStatus(resp: ByteArray) {
        if ((resp.size != 2 && resp.size != 4) ||
            (resp[0].toInt() and 0xFF) != 0x90 ||
            (resp[1].toInt() and 0xFF) != 0x00
        ) {
            throw IllegalStateException("Gen4 command rejected (${ByteUtils.bytesToHex(resp)})")
        }
    }

    suspend fun readConfiguration(): Gen4Config {
        val resp = cmd(0xC6)
        if (resp.size != 30 && resp.size != 32 && resp.size != 34) {
            throw IllegalStateException("Unexpected Gen4 config length: ${resp.size}")
        }
        return Gen4Config(resp.copyOf(30))
    }

    suspend fun readVersion(): ByteArray = cmd(0xCC)

    suspend fun writeConfiguration(newConfig: Gen4Config, permanent: Boolean = false) {
        checkStatus(cmd(if (permanent) 0xF1 else 0xF0, newConfig.bytes))
        password = newConfig.password
    }

    suspend fun readBlock(block: Int): ByteArray {
        val resp = cmd(0xCE, byteArrayOf(block.toByte()))
        if (resp.size != 16 && resp.size != 18) {
            throw IllegalStateException("Unexpected Gen4 block length: ${resp.size}")
        }
        return resp.copyOf(16)
    }

    suspend fun writeBlock(block: Int, data: ByteArray) {
        require(data.size == 16)
        checkStatus(cmd(0xCD, byteArrayOf(block.toByte(), *data)))
    }
}
