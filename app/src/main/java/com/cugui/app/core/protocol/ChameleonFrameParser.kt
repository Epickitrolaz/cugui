package com.cugui.app.core.protocol

import com.cugui.app.core.model.ChameleonMessage

/**
 * Self-healing frame parser for Chameleon Ultra/Lite binary protocol:
 * [0]   SOF = 0x11
 * [1]   SOF_LRC = 0xEF
 * [2..3] Command (uint16 BE)
 * [4..5] Status (uint16 BE)
 * [6..7] Data length (uint16 BE, <= 4096)
 * [8]   Header LRC = lrc(bytes[0..7]) -- note: protocol uses lrc(bytes[2..7])? Let's match exact firmware/ChameleonUltraGUI!
 * Wait: in ChameleonUltraGUI chameleon.dart line 96:
 *   frameList.add(lrcCalc(frameList.sublist(2, 8))); // when encoding
 *   dataBuffer[dataPosition] != lrcCalc(dataBuffer.sublist(0, 8)) // when decoding!
 *   Why do both match? Because frameList[0] + frameList[1] = 0x11 + 0xEF = 0x100 = 0 mod 256!
 *   So lrc(bytes[0..7]) == lrc(bytes[2..7])!
 */
class ChameleonFrameParser(
    private val onError: ((String) -> Unit)? = null
) {
    companion object {
        const val SOF: Int = 0x11
        const val SOF_LRC: Int = 0xEF
        const val MAX_DATA_LENGTH: Int = 4096

        fun lrc(bytes: ByteArray, start: Int = 0, endExclusive: Int = bytes.size): Int {
            var sum = 0
            for (i in start until endExclusive) {
                sum = (sum + (bytes[i].toInt() and 0xFF)) and 0xFF
            }
            return (0x100 - sum) and 0xFF
        }

        fun encodeFrame(command: Int, status: Int = 0, data: ByteArray? = null): ByteArray {
            val dataLen = data?.size ?: 0
            require(dataLen <= MAX_DATA_LENGTH) { "Payload exceeds $MAX_DATA_LENGTH bytes" }
            val frame = ByteArray(10 + dataLen)
            frame[0] = SOF.toByte()
            frame[1] = SOF_LRC.toByte()
            frame[2] = ((command shr 8) and 0xFF).toByte()
            frame[3] = (command and 0xFF).toByte()
            frame[4] = ((status shr 8) and 0xFF).toByte()
            frame[5] = (status and 0xFF).toByte()
            frame[6] = ((dataLen shr 8) and 0xFF).toByte()
            frame[7] = (dataLen and 0xFF).toByte()
            frame[8] = lrc(frame, 2, 8).toByte()
            if (data != null && dataLen > 0) {
                System.arraycopy(data, 0, frame, 9, dataLen)
            }
            frame[9 + dataLen] = lrc(frame, 0, 9 + dataLen).toByte()
            return frame
        }
    }

    private val buffer = ArrayList<Byte>(256)

    @Synchronized
    fun reset() {
        buffer.clear()
    }

    @Synchronized
    fun feed(chunk: ByteArray): List<ChameleonMessage> {
        for (b in chunk) {
            buffer.add(b)
        }
        val messages = mutableListOf<ChameleonMessage>()

        while (buffer.size >= 2) {
            // Find SOF (0x11, 0xEF)
            val b0 = buffer[0].toInt() and 0xFF
            if (b0 != SOF) {
                val sofIdx = findNextSof(1)
                if (sofIdx > 0) {
                    onError?.invoke("Skipped $sofIdx garbage bytes before SOF")
                    discardPrefix(sofIdx)
                } else {
                    onError?.invoke("Discarded ${buffer.size} non-SOF bytes")
                    buffer.clear()
                }
                continue
            }

            val b1 = buffer[1].toInt() and 0xFF
            if (b1 != SOF_LRC) {
                onError?.invoke("Invalid SOF LRC: 0x${b1.toString(16)}")
                discardPrefix(1)
                continue
            }

            if (buffer.size < 9) break

            val header = ByteArray(9) { buffer[it] }
            val expectedHeaderLrc = lrc(header, 0, 8)
            val actualHeaderLrc = header[8].toInt() and 0xFF
            if (actualHeaderLrc != expectedHeaderLrc) {
                onError?.invoke("Header LRC mismatch (expected $expectedHeaderLrc, got $actualHeaderLrc)")
                discardPrefix(2)
                continue
            }

            val dataLength = ByteUtils.bytesToU16BE(header, 6)
            if (dataLength > MAX_DATA_LENGTH) {
                onError?.invoke("Invalid frame length: $dataLength")
                discardPrefix(2)
                continue
            }

            val totalLength = 10 + dataLength
            if (buffer.size < totalLength) break

            val fullFrame = ByteArray(totalLength) { buffer[it] }
            val expectedTailLrc = lrc(fullFrame, 0, totalLength - 1)
            val actualTailLrc = fullFrame[totalLength - 1].toInt() and 0xFF
            if (actualTailLrc != expectedTailLrc) {
                onError?.invoke("Tail LRC mismatch (expected $expectedTailLrc, got $actualTailLrc)")
                discardPrefix(2)
                continue
            }

            val command = ByteUtils.bytesToU16BE(fullFrame, 2)
            val status = ByteUtils.bytesToU16BE(fullFrame, 4)
            val payload = if (dataLength > 0) fullFrame.copyOfRange(9, 9 + dataLength) else ByteArray(0)
            messages.add(ChameleonMessage(command = command, status = status, data = payload))
            discardPrefix(totalLength)
        }

        // If buffer has 1 byte and it isn't SOF, drop it immediately
        if (buffer.size == 1 && (buffer[0].toInt() and 0xFF) != SOF) {
            buffer.clear()
        }

        return messages
    }

    private fun findNextSof(fromIndex: Int): Int {
        for (i in fromIndex until buffer.size) {
            if ((buffer[i].toInt() and 0xFF) == SOF) {
                return i
            }
        }
        return -1
    }

    private fun discardPrefix(count: Int) {
        if (count >= buffer.size) {
            buffer.clear()
        } else if (count > 0) {
            buffer.subList(0, count).clear()
        }
    }
}
