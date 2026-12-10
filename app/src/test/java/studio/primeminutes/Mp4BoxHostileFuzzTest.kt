package studio.primeminutes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.audio.Mp4Tags
import java.io.File
import kotlin.random.Random

/**
 * E6 hostile/truncated MP4-M4A coverage for [Mp4Tags] (the one pure-JVM box parser in main):
 * truncated headers, extended-size lies, unsigned-huge sizes, hostile meta boxes, oversized
 * stco/co64 counts, deep nesting, zero-size boxes, truncation sweeps and seeded mutations.
 * Every case must terminate promptly, without a crash escaping the parser and without
 * allocating against a merely-claimed box size. Pure JVM (temp files only).
 */
class Mp4BoxHostileFuzzTest {

    private fun be32(v: Int) =
        byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    private fun be64(v: Long): ByteArray = ByteArray(8) { i -> (v ushr (56 - 8 * i)).toByte() }

    private fun ascii(s: String) = s.toByteArray(Charsets.US_ASCII)

    private fun box(type: String, body: ByteArray) = be32(8 + body.size) + ascii(type) + body

    private fun concat(vararg parts: ByteArray): ByteArray = parts.fold(ByteArray(0)) { acc, p -> acc + p }

    private val ftyp = box("ftyp", ascii("mp42") + be32(0) + ascii("mp42"))
    private val mdatPayload = ByteArray(64) { it.toByte() }
    private val mdat = box("mdat", mdatPayload)

    private fun withTemp(bytes: ByteArray, block: (File) -> Unit) {
        val f = File.createTempFile("hostile", ".m4a")
        try {
            f.writeBytes(bytes)
            block(f)
        } finally {
            f.delete()
        }
    }

    private fun writeResult(bytes: ByteArray): Boolean {
        val src = File.createTempFile("hostile_src", ".m4a")
        val dest = File.createTempFile("hostile_dest", ".m4a")
        return try {
            src.writeBytes(bytes)
            Mp4Tags.write(src, dest, primeminutes = "BLOB", title = "T", description = "D", coverJpeg = null, lyrics = "L")
        } finally {
            src.delete(); dest.delete()
        }
    }

    private fun readBe32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    private fun readBe64(b: ByteArray, o: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[o + i].toLong() and 0xFF)
        return v
    }

    private fun indexOf(hay: ByteArray, needle: ByteArray, from: Int = 0): Int {
        var i = from
        while (i + needle.size <= hay.size) {
            var j = 0
            while (j < needle.size) {
                if (hay[i + j] != needle[j]) break
                j++
            }
            if (j == needle.size) return i
            i++
        }
        return -1
    }

    /** moov with trak>mdia>minf>stbl>stco(co64) whose single entry points at the mdat payload. */
    private fun mp4WithChunkTable(co64: Boolean, claimedCount: Int, moovFirst: Boolean = true): ByteArray {
        fun build(entry: Long): ByteArray {
            val entryBox = if (co64) {
                box("stco", be32(0) + be32(claimedCount) + be64(entry)) // placeholder type, fixed below
            } else {
                box("stco", be32(0) + be32(claimedCount) + be32(entry.toInt()))
            }
            val table = if (co64) {
                // rebuild with the real co64 fourcc carrying a 64-bit entry
                val body = be32(0) + be32(claimedCount) + be64(entry)
                box("co64", body)
            } else entryBox
            val stbl = box("stbl", table)
            val trak = box("trak", box("mdia", box("minf", stbl)))
            return box("moov", box("mvhd", ByteArray(8)) + trak)
        }
        val probe = build(0)
        val entry = if (moovFirst) (ftyp.size + probe.size + 8).toLong() else (ftyp.size + 8).toLong()
        val moov = build(entry)
        return if (moovFirst) concat(ftyp, moov, mdat) else concat(ftyp, mdat, moov)
    }

    private fun freeformItem(blob: String): ByteArray = box(
        "----",
        box("mean", be32(0) + ascii("studio.primeminutes")) +
            box("name", be32(0) + ascii("PRIMEMINUTES")) +
            box("data", be32(1) + be32(0) + blob.toByteArray(Charsets.UTF_8)),
    )

    private fun fileWithIlstInUdtaMeta(metaBody: ByteArray): ByteArray {
        val moov = box("moov", box("mvhd", ByteArray(8)) + box("udta", box("meta", metaBody)))
        return concat(ftyp, moov, mdat)
    }

    /** Assert dest's single stco/co64 entry was shifted to land exactly on the mdat payload. */
    private fun assertTablePointsAtPayload(out: ByteArray, fourcc: String) {
        val at = indexOf(out, ascii(fourcc))
        assertTrue(at >= 0)
        val shifted = if (fourcc == "co64") readBe64(out, at + 12) else readBe32(out, at + 12).toLong() and 0xFFFFFFFFL
        assertTrue(shifted >= 0)
        assertTrue(shifted + 63 < out.size)
        assertEquals(0, out[shifted.toInt()].toInt())
        assertEquals(63, out[shifted.toInt() + 63].toInt())
    }

    /** ftyp [+free pad] + moov(trak>...>stco/co64 with one raw [entry]) + mdat. */
    private fun fileWithTableEntry(co64: Boolean, entry: Long, freePad: Int = 0): ByteArray {
        val table = if (co64) box("co64", be32(0) + be32(1) + be64(entry)) else box("stco", be32(0) + be32(1) + be32(entry.toInt()))
        val trak = box("trak", box("mdia", box("minf", box("stbl", table))))
        val moov = box("moov", box("mvhd", ByteArray(8)) + trak)
        val free = if (freePad > 0) box("free", ByteArray(freePad)) else ByteArray(0)
        return concat(ftyp, free, moov, mdat)
    }

    private fun covrItem(jpeg: ByteArray, junkChild: Boolean = false): ByteArray {
        val junk = if (junkChild) box("junk", ByteArray(3)) else ByteArray(0)
        return box("covr", junk + box("data", be32(13) + be32(0) + jpeg))
    }

    private fun fileWithUdtas(udtaIlstItems: List<ByteArray>): ByteArray {
        val udtas = udtaIlstItems.fold(ByteArray(0)) { acc, items ->
            acc + box("udta", box("meta", be32(0) + box("ilst", items)))
        }
        return concat(ftyp, box("moov", box("mvhd", ByteArray(8)) + udtas), mdat)
    }

    // ---------- valid files still round-trip ----------

    @Test fun validFileRoundTripsBlobAndCover() {
        withTemp(concat(ftyp, box("moov", box("mvhd", ByteArray(96))), mdat)) { src ->
            val dest = File.createTempFile("hostile_dest", ".m4a")
            try {
                val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 0xFF.toByte(), 0xD9.toByte())
                assertTrue(Mp4Tags.write(src, dest, "HELLO_BLOB", "T", "D", jpeg, "L"))
                assertEquals("HELLO_BLOB", Mp4Tags.readSessionBlob(dest))
                assertTrue(jpeg.contentEquals(Mp4Tags.readCover(dest)))
            } finally {
                dest.delete()
            }
        }
    }

    @Test fun moovAfterMdatLayoutRoundTrips() {
        val bytes = mp4WithChunkTable(co64 = false, claimedCount = 1, moovFirst = false)
        withTemp(bytes) { src ->
            val dest = File.createTempFile("hostile_dest", ".m4a")
            try {
                assertTrue(Mp4Tags.write(src, dest, "LATE_MOOV_BLOB", "T", null, null, null))
                assertEquals("LATE_MOOV_BLOB", Mp4Tags.readSessionBlob(dest))
                // The rewritten stco must land on the mdat payload, not merely exist.
                assertTablePointsAtPayload(dest.readBytes(), "stco")
            } finally {
                dest.delete()
            }
        }
    }

    @Test fun bothFullBoxAndBareQuickTimeMetaReadIlst() {
        val ilst = box("ilst", freeformItem("META_BLOB"))
        withTemp(fileWithIlstInUdtaMeta(be32(0) + ilst)) { f ->
            assertEquals("META_BLOB", Mp4Tags.readSessionBlob(f))
        }
        // Bare QuickTime meta: children immediately after the header, no version/flags.
        withTemp(fileWithIlstInUdtaMeta(ilst)) { f ->
            assertEquals("META_BLOB", Mp4Tags.readSessionBlob(f))
        }
    }

    // ---------- truncated / garbage inputs: null reads, refused writes, no crash ----------

    @Test fun truncatedAndGarbageFilesAreRejectedCleanly() {
        val fixtures = listOf(
            ByteArray(0),
            byteArrayOf(0, 0, 0),
            ByteArray(4096) { Random(42).nextInt(256).toByte() },
            be32(16) + ascii("ftyp"),                                            // header only, no payload
            be32(1) + ascii("moov") + byteArrayOf(0, 0, 0),                      // largesize truncated
            be32(1) + ascii("moov") + be64(8),                                   // largesize < its own header
            be32(1) + ascii("moov") + be64(0),                                   // largesize zero
            be32(1) + ascii("moov") + be64(-1),                                  // largesize all-ones
            concat(ftyp, be32(1) + ascii("moov") + be64(Long.MAX_VALUE)),        // largesize Long.MAX_VALUE at pos > 0 (end wraps)
            be32(-1) + ascii("moov") + ByteArray(16),                            // size 0xFFFFFFFF (unsigned huge)
            be32(4) + ascii("moov") + ByteArray(16),                             // size < header
            be32(10_000) + ascii("moov") + ByteArray(8),                         // moov claims past EOF
            be32(0) + ascii("moov") + ByteArray(8),                              // size 0 = to EOF, no mdat
            concat(ftyp, be32(1_000_000) + ascii("mdat") + ByteArray(8)),        // mdat claims past EOF, no moov
        )
        for (bytes in fixtures) {
            withTemp(bytes) { f ->
                assertNull(Mp4Tags.readSessionBlob(f))
                assertNull(Mp4Tags.readCover(f))
            }
            assertTrue("write must refuse garbage", !writeResult(bytes))
        }
    }

    @Test fun hostileMetaShapesReadAsAbsent() {
        // meta too small to hold even version/flags
        withTemp(fileWithIlstInUdtaMeta(ByteArray(0))) { f ->
            assertNull(Mp4Tags.readSessionBlob(f))
        }
        // FullBox meta whose first child claims a huge size (corrupt hdlr)
        val corruptHdlr = be32(-1) + ascii("hdlr") + ByteArray(8)
        withTemp(fileWithIlstInUdtaMeta(be32(0) + corruptHdlr)) { f ->
            assertNull(Mp4Tags.readSessionBlob(f))
            assertNull(Mp4Tags.readCover(f))
        }
        // ilst claiming 500MB inside a ~200-byte file: must not allocate against the claim.
        val hugeIlst = be32(500_000_000) + ascii("ilst") + freeformItem("X")
        withTemp(fileWithIlstInUdtaMeta(be32(0) + hugeIlst)) { f ->
            assertNull(Mp4Tags.readSessionBlob(f))
            assertNull(Mp4Tags.readCover(f))
        }
    }

    @Test fun hostileTinyAtomsInsideIlstAreSkipped() {
        // 'name' atom of size 8 has no room for its FullBox prefix; 'data' likewise needs 16.
        val tinyName = be32(8) + ascii("name")
        val tinyData = be32(8) + ascii("data")
        val item = box("----", tinyName + tinyData + box("name", be32(0) + ascii("PRIMEMINUTES")))
        withTemp(fileWithIlstInUdtaMeta(be32(0) + box("ilst", item))) { f ->
            assertNull(Mp4Tags.readSessionBlob(f))
        }
        // covr whose data atom claims an unsigned-huge size
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        val hostileCovr = box("covr", be32(-1) + ascii("data") + be32(13) + be32(0) + jpeg)
        withTemp(fileWithIlstInUdtaMeta(be32(0) + box("ilst", hostileCovr))) { f ->
            assertNull(Mp4Tags.readCover(f))
        }
    }

    // ---------- chunk-offset tables: hostile counts, truncation, shift correctness ----------
    // A table that cannot be adjusted exactly must refuse the rewrite (false), never emit an
    // unplayable file with unshifted/wrapped offsets and report success.

    @Test(timeout = 15_000) fun stcoWithHostileClaimedCountsIsRefused() {
        // 0x7FFFFFFF, 0x80000000 and 0xFFFFFFFF: the high-bit counts must not become negative
        // Int counts that shift zero entries and still report success.
        for (claimed in listOf(Int.MAX_VALUE, Int.MIN_VALUE, -1)) {
            assertTrue(
                "stco count $claimed",
                !writeResult(mp4WithChunkTable(co64 = false, claimedCount = claimed)),
            )
        }
    }

    @Test(timeout = 15_000) fun co64WithHostileClaimedCountsIsRefused() {
        for (claimed in listOf(Int.MAX_VALUE, Int.MIN_VALUE, -1)) {
            assertTrue(
                "co64 count $claimed",
                !writeResult(mp4WithChunkTable(co64 = true, claimedCount = claimed)),
            )
        }
    }

    @Test fun truncatedStcoAtEndOfMoovIsRefused() {
        // stco of size 12 (no entry count) as the very last bytes of moov: reading the count
        // would step past the buffer in the old code; now the rewrite is refused outright.
        val truncatedStco = be32(12) + ascii("stco") + be32(0)
        val trak = box("trak", box("mdia", box("minf", box("stbl", truncatedStco))))
        val moov = box("moov", trak)
        assertTrue(!writeResult(concat(ftyp, moov, mdat)))
    }

    @Test(timeout = 15_000) fun deeplyNestedContainersAreRefusedWithoutStackOverflow() {
        var inner: ByteArray = box("stbl", box("stco", be32(0) + be32(1) + be32(0)))
        repeat(5000) { inner = box("trak", inner) }
        val bytes = concat(ftyp, box("moov", inner), mdat)
        // Must terminate promptly AND refuse: depth-capped tables stay unshifted, so a
        // "successful" rewrite would be unplayable.
        assertTrue(!writeResult(bytes))
    }

    @Test(timeout = 15_000) fun zeroSizeChildBoxInsideMoovIsRefused() {
        val zeroChild = be32(0) + ascii("trak")
        val moov = box("moov", zeroChild + box("mvhd", ByteArray(8)))
        withTemp(concat(ftyp, moov, mdat)) { f ->
            assertNull(Mp4Tags.readSessionBlob(f))
        }
        assertTrue(!writeResult(concat(ftyp, moov, mdat)))
    }

    // ---------- P0-1/P0-2 overflow fixtures ----------

    @Test fun largesizeLongMaxAtNonzeroOffsetIsRejected() {
        // offset + size would wrap signed Long negative at pos = ftyp.size; subtraction
        // validation rejects it instead of letting a negative end slip past the guards.
        val bytes = concat(ftyp, be32(1) + ascii("moov") + be64(Long.MAX_VALUE))
        withTemp(bytes) { f ->
            assertNull(Mp4Tags.readSessionBlob(f))
            assertNull(Mp4Tags.readCover(f))
        }
        assertTrue(!writeResult(bytes))
    }

    @Test fun intMaxChildSizeAtNonzeroOffsetIsRejected() {
        // ilst item at p > 0 claiming Int.MAX_VALUE bytes: p + sz would wrap signed Int.
        val hostileItem = be32(Int.MAX_VALUE) + ascii("----") + ByteArray(16)
        withTemp(fileWithIlstInUdtaMeta(be32(0) + hostileItem)) { f ->
            assertNull(Mp4Tags.readSessionBlob(f))
            assertNull(Mp4Tags.readCover(f))
        }
        // Same lie as a moov child on the write path: strict framing refuses the rewrite.
        val moov = box("moov", box("mvhd", ByteArray(8)) + be32(Int.MAX_VALUE) + ascii("trak") + ByteArray(8))
        assertTrue(!writeResult(concat(ftyp, moov, mdat)))
    }

    @Test fun stcoEntryOverflowInBothDirectionsIsRefused() {
        // 0xFFFFFFF0 + positive shift (grown moov) wraps past 0xFFFFFFFF.
        assertTrue(!writeResult(fileWithTableEntry(co64 = false, entry = 0xFFFF_FFF0L)))
        // 8 + negative shift (dropped 512-byte free pad) wraps below zero.
        assertTrue(!writeResult(fileWithTableEntry(co64 = false, entry = 8L, freePad = 512)))
        // Control: the same negative-shift layout with a mid-range entry still rewrites fine.
        val ok = fileWithTableEntry(co64 = false, entry = 5000L, freePad = 512)
        withTemp(ok) { src ->
            val dest = File.createTempFile("hostile_dest", ".m4a")
            try {
                assertTrue(Mp4Tags.write(src, dest, "NEG_SHIFT_BLOB", "T", null, null, null))
                assertEquals("NEG_SHIFT_BLOB", Mp4Tags.readSessionBlob(dest))
            } finally {
                dest.delete()
            }
        }
    }

    @Test fun co64EntryOverflowInBothDirectionsIsRefused() {
        // 0xFFFFFFFFFFFFFFFC + positive shift wraps past ULong.MAX_VALUE.
        assertTrue(!writeResult(fileWithTableEntry(co64 = true, entry = -4L)))
        // 8 + negative shift wraps below zero.
        assertTrue(!writeResult(fileWithTableEntry(co64 = true, entry = 8L, freePad = 512)))
    }

    // ---------- P1-1 multi-udta reads, cover preservation, PNG labelling ----------

    @Test fun multiUdtaReadCoverPreservationAndPngLabelling() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 9, 8, 0xFF.toByte(), 0xD9.toByte())
        // First udta carries an ilst without our tags (encoder-style); the tags live in the second.
        // The covr's data atom is NOT the first child (junk child precedes it).
        val multi = fileWithUdtas(
            listOf(
                box("free", ByteArray(4)),
                freeformItem("SECOND_BLOB") + covrItem(jpeg, junkChild = true),
            ),
        )
        withTemp(multi) { f ->
            assertEquals("SECOND_BLOB", Mp4Tags.readSessionBlob(f))
            assertTrue(jpeg.contentEquals(Mp4Tags.readCover(f)))
        }
        // Re-tagging with coverJpeg == null (the session edit path) preserves the old cover.
        withTemp(multi) { src ->
            val dest = File.createTempFile("hostile_dest", ".m4a")
            try {
                assertTrue(Mp4Tags.write(src, dest, "RETAGGED", "T", null, null, null))
                assertEquals("RETAGGED", Mp4Tags.readSessionBlob(dest))
                assertTrue(jpeg.contentEquals(Mp4Tags.readCover(dest)))
            } finally {
                dest.delete()
            }
        }
        // A PNG cover is written with covr data type 14 (PNG), not 13 (JPEG), and round-trips.
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3)
        withTemp(multi) { src ->
            val dest = File.createTempFile("hostile_dest", ".m4a")
            try {
                assertTrue(Mp4Tags.write(src, dest, "PNG_BLOB", "T", null, png, null))
                assertTrue(png.contentEquals(Mp4Tags.readCover(dest)))
                val out = dest.readBytes()
                val covrAt = indexOf(out, ascii("covr"))
                assertTrue(covrAt >= 0)
                // covr[data[size]["data"][type=14]...]: type field sits 12 bytes past 'covr'.
                assertEquals(14, readBe32(out, covrAt + 12))
            } finally {
                dest.delete()
            }
        }
    }

    // ---------- Round-2 P0-1: non-classic containers are refused, source untouched ----------

    @Test fun nonClassicContainersAreRefusedAndSourceUnchanged() {
        val moov = box("moov", box("mvhd", ByteArray(8)))
        val fixtures = listOf(
            concat(ftyp, moov, mdat, mdat),                                        // multi-mdat
            concat(ftyp, moov, moov, mdat),                                        // multi-moov
            concat(ftyp, ftyp, moov, mdat),                                        // multi-ftyp
            concat(ftyp, moov, box("moof", ByteArray(16)), mdat),                 // fragmented: moof
            concat(ftyp, box("sidx", ByteArray(8)), moov, mdat),                  // fragmented: sidx
        )
        for (bytes in fixtures) {
            withTemp(bytes) { src ->
                val before = src.readBytes()
                val dest = File.createTempFile("hostile_dest", ".m4a")
                try {
                    assertTrue(
                        "write must refuse non-classic container",
                        !Mp4Tags.write(src, dest, "BLOB", "T", null, null, null),
                    )
                    assertTrue(
                        "source must be byte-for-byte unchanged",
                        before.contentEquals(src.readBytes()),
                    )
                } finally {
                    dest.delete()
                }
            }
        }
    }

    // ---------- Round-2 P1-1: mdat rewrite planning (no 4GB fixture needed) ----------

    @Test fun mdatPlanUpgradesEofHeaderPast4GbExactly() {
        // EOF-sized mdat in source: 8-byte header, total size just past 4GB. Rewriting with an
        // explicit largesize header grows the box by 8: payload 0x1_0000_0000, total 0x1_0000_0010.
        val plan = Mp4Tags.planMdatRewrite(headerLen = 8, size = 0x1_0000_0008L)!!
        assertEquals(16, plan.headerLen)
        assertEquals(0x1_0000_0000L, plan.payloadLen)
        assertEquals(0x1_0000_0010L, plan.boxSize)
        val expected = byteArrayOf(0, 0, 0, 1) + ascii("mdat") + byteArrayOf(0, 0, 0, 1, 0, 0, 0, 0x10)
        assertTrue(expected.contentEquals(Mp4Tags.mdatHeader(plan)))
        // Ordinary small mdat keeps an 8-byte explicit header and its exact size.
        val small = Mp4Tags.planMdatRewrite(headerLen = 8, size = 1000L)!!
        assertEquals(8, small.headerLen)
        assertEquals(992L, small.payloadLen)
        assertEquals(1000L, small.boxSize)
        assertTrue((be32(1000) + ascii("mdat")).contentEquals(Mp4Tags.mdatHeader(small)))
        // Already-largesize source keeps 16 bytes and its exact size.
        val large = Mp4Tags.planMdatRewrite(headerLen = 16, size = 0x1_0000_0010L)!!
        assertEquals(16, large.headerLen)
        assertEquals(0x1_0000_0000L, large.payloadLen)
        assertEquals(0x1_0000_0010L, large.boxSize)
    }

    @Test fun mdatPlanRefusesOverflowInsteadOfWrapping() {
        // Payload that cannot fit a rewritten box inside Long.MAX_VALUE: refuse, never wrap.
        assertNull(Mp4Tags.planMdatRewrite(headerLen = 8, size = Long.MAX_VALUE))
        assertNull(Mp4Tags.planMdatRewrite(headerLen = 8, size = Long.MAX_VALUE - 7))
        // A 16-byte header never grows, so even Long.MAX_VALUE sizes exactly (no upgrade, no wrap).
        assertTrue(Mp4Tags.planMdatRewrite(headerLen = 16, size = Long.MAX_VALUE - 14) != null)
        assertTrue(Mp4Tags.planMdatRewrite(headerLen = 8, size = Long.MAX_VALUE - 8) != null) // upgrade lands exactly on MAX
        // Boundary that exactly fits stays plannable; nonsense inputs are refused too.
        assertTrue(Mp4Tags.planMdatRewrite(headerLen = 16, size = Long.MAX_VALUE) != null)
        assertNull(Mp4Tags.planMdatRewrite(headerLen = 8, size = 7L))
        assertNull(Mp4Tags.planMdatRewrite(headerLen = 12, size = 1000L))
    }

    @Test fun mdatContentDeltaUsesRewrittenHeaderLength() {
        // Source mdat content starts at 208 (box at 200 with an 8-byte header). Output layout
        // [ftyp=24][moov=100][mdat]: with the upgraded 16-byte header the new content starts
        // at 140, i.e. delta includes the +8 header growth (an 8-byte header would give -76).
        val plan = Mp4Tags.planMdatRewrite(headerLen = 8, size = 0x1_0000_0008L)!!
        val delta = Mp4Tags.mdatContentDelta(ftypSize = 24L, newMoovSize = 100L, plan = plan, oldContentOffset = 208L)
        assertEquals(24L + 100L + 16L - 208L, delta)
        assertEquals(-68L, delta)
        // Control: no upgrade (8-byte header kept) — delta has no +8.
        val smallPlan = Mp4Tags.planMdatRewrite(headerLen = 8, size = 1000L)!!
        assertEquals(
            -76L,
            Mp4Tags.mdatContentDelta(ftypSize = 24L, newMoovSize = 100L, plan = smallPlan, oldContentOffset = 208L),
        )
    }

    // ---------- sweeps: every truncation point and seeded mutations ----------

    @Test(timeout = 60_000) fun everyTruncationPointOfAValidFileIsSafe() {
        val valid = mp4WithChunkTable(co64 = false, claimedCount = 1)
        val f = File.createTempFile("hostile_sweep", ".m4a")
        try {
            var cut = 0
            while (cut <= valid.size) {
                f.writeBytes(valid.copyOf(cut))
                Mp4Tags.readSessionBlob(f)
                Mp4Tags.readCover(f)
                writeResult(valid.copyOf(cut))
                cut += 3
            }
        } finally {
            f.delete()
        }
    }

    @Test(timeout = 60_000) fun seededMutationsNeverThrow() {
        val valid = mp4WithChunkTable(co64 = true, claimedCount = 1)
        val rnd = Random(20261210)
        val f = File.createTempFile("hostile_mut", ".m4a")
        try {
            repeat(150) {
                val mutated = valid.copyOf()
                repeat(8) {
                    mutated[rnd.nextInt(mutated.size)] = rnd.nextInt(256).toByte()
                }
                f.writeBytes(mutated)
                Mp4Tags.readSessionBlob(f)
                Mp4Tags.readCover(f)
                writeResult(mutated)
            }
        } finally {
            f.delete()
        }
    }
}
