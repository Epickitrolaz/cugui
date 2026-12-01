package com.cugui.app

import com.cugui.app.core.model.CardSave
import com.cugui.app.core.model.Iso7816Entry
import com.cugui.app.core.model.TagType
import com.cugui.app.core.iso7816.EmvReader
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

    @Test
    fun emvParseEntriesExtractsPanExpiryAndHolder() {
        // Representative transcript of the firmware EMV scan (6005): each
        // response already includes the 9000 status word.
        val entries = listOf(
            Iso7816Entry(
                title = "SELECT PPSE",
                apduHex = "",
                responseHex = "6F2D840E325041592E5359532E4444463031A51BBF0C1861164F07A0000000031010500B56495341204352454449549000"
            ),
            Iso7816Entry(
                title = "SELECT AID",
                apduHex = "",
                responseHex = "6F2B8407A0000000031010A520500B56495341204352454449549F38109F66049F02069F03069F1A0295055A029000"
            ),
            Iso7816Entry(
                title = "GET PROCESSING OPTIONS",
                apduHex = "",
                responseHex = "770A820219809404080101009000"
            ),
            Iso7816Entry(
                title = "READ RECORD",
                apduHex = "",
                responseHex = "701B5A0841111111111111115F24032512315F20084A4F484E20444F459000"
            )
        )

        val info = EmvReader.parseEntries(entries)

        assertEquals("Visa", info.brand)
        assertEquals("4111111111111111", info.pan)
        assertEquals("12/25", info.expiry)
        assertEquals("JOHN DOE", info.holder)
        assertTrue(info.isUseful())
    }
}
