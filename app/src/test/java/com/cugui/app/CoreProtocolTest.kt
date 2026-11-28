package com.cugui.app

import com.cugui.app.core.model.CardSave
import com.cugui.app.core.model.TagType
import com.cugui.app.core.protocol.ByteUtils
import com.cugui.app.core.protocol.ChameleonFrameParser
import com.cugui.app.core.protocol.SlipCodec
import com.cugui.app.core.storage.CardConverters
import com.cugui.app.core.storage.NdefParser
import org.junit.Assert.*
import org.junit.Test

class CoreProtocolTest {

    @Test
    fun frameEncodeDecodeAndSelfHealingResync() {
        val frame1 = ChameleonFrameParser.encodeFrame(1000, 0, byteArrayOf(0x02, 0x00))
        val frame2 = ChameleonFrameParser.encodeFrame(1018, 0, byteArrayOf(0x03))

        val errors = mutableListOf<String>()
        val parser = ChameleonFrameParser { errors.add(it) }

        // Feed garbage bytes + fragmented frame1 + corrupted frame + frame2
        val noise = byteArrayOf(0x55, 0xAA.toByte(), 0x11, 0x00)
        val combined = noise + frame1 + frame2

        // Feed 3 bytes at a time (simulating small BLE MTU packets)
        val decoded = mutableListOf<com.cugui.app.core.model.ChameleonMessage>()
        var idx = 0
        while (idx < combined.size) {
            val end = minOf(idx + 3, combined.size)
            decoded.addAll(parser.feed(combined.copyOfRange(idx, end)))
            idx = end
        }

        assertEquals(2, decoded.size)
        assertEquals(1000, decoded[0].command)
        assertArrayEquals(byteArrayOf(0x02, 0x00), decoded[0].data)
        assertEquals(1018, decoded[1].command)
        assertArrayEquals(byteArrayOf(0x03), decoded[1].data)
        assertTrue(errors.isNotEmpty())
    }

    @Test
    fun slipEncodeDecodeRoundTrip() {
        val payload = byteArrayOf(0x01, 0xC0.toByte(), 0xDB.toByte(), 0x42, 0xC0.toByte())
        val encoded = SlipCodec.encode(payload)
        val decoder = SlipCodec.Decoder()
        val out = decoder.feed(encoded)
        assertEquals(1, out.size)
        assertArrayEquals(payload, out[0])
    }

    @Test
    fun flipperNfcImportExportRoundTrip() {
        val sample = """
            Filetype: Flipper NFC device
            Version: 4
            Device type: Mifare Classic
            UID: DE AD BE EF
            ATQA: 00 04
            SAK: 08
            Mifare Classic type: 1K
            Data format version: 2
            Block 0: DE AD BE EF 22 08 04 00 00 00 00 00 00 00 00 00
            Block 1: 00 01 02 03 04 05 06 07 08 09 0A 0B 0C 0D 0E 0F
        """.trimIndent()
        val card = CardConverters.flipperNfcToCard(sample, "office")
        assertEquals("DE AD BE EF", card.uid)
        assertEquals(0x08, card.sak)
        assertEquals(2, card.data.size)

        val exported = CardConverters.exportFlipperNfc(card)
        assertTrue(exported.contains("UID: DE AD BE EF"))
        assertTrue(exported.contains("SAK: 08"))
    }

    @Test
    fun ndefUriDecodingFromNtagPages() {
        // TLV 0x03 len 13, NDEF short URI record https://example.com
        val ndefMsg = byteArrayOf(
            0xD1.toByte(), 0x01, 0x0C, 0x55, // TNF=1, SR, Type='U', len=12
            0x04, // https://
            'e'.code.toByte(), 'x'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte(),
            'p'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(), '.'.code.toByte(),
            'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte()
        )
        val mem = byteArrayOf(0x03, ndefMsg.size.toByte(), *ndefMsg, 0xFE.toByte(), 0x00, 0x00)
        val pages = mutableListOf(
            ByteArray(4), ByteArray(4), ByteArray(4), ByteArray(4)
        )
        for (i in mem.indices step 4) {
            val end = minOf(i + 4, mem.size)
            val p = ByteArray(4)
            System.arraycopy(mem, i, p, 0, end - i)
            pages.add(p)
        }
        val card = CardSave(uid = "04 11 22 33 44 55 66", name = "Test NTAG", tag = TagType.NTAG_213, data = pages)
        val records = NdefParser.parseFromCard(card)
        assertEquals(1, records.size)
        assertEquals("URI", records[0].kind)
        assertEquals("https://example.com", records[0].content)
    }

    @Test
    fun ioProxComposeMatchesExpected() {
        val raw = ByteUtils.composeIoProx(version = 1, facilityCode = 12, cardNumber = 3456)
        assertEquals(16, raw.size)
        assertEquals(1, raw[0].toInt() and 0xFF)
        assertEquals(12, raw[1].toInt() and 0xFF)
        assertEquals("3456 (Ver: 1, FC: 12)", ByteUtils.decodeIoProxSummary(raw))
    }
}
