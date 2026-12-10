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

    @Test(timeout = 15_000) fun stcoWithHugeClaimedCountAdjustsOnlyRealEntries() {
        val bytes = mp4WithChunkTable(co64 = false, claimedCount = Int.MAX_VALUE)
        withTemp(bytes) { src ->
            val dest = File.createTempFile("hostile_dest", ".m4a")
            try {
                assertTrue(Mp4Tags.write(src, dest, "STCO_BLOB", "T", null, null, null))
                val out = dest.readBytes()
                val at = indexOf(out, ascii("stco"))
                assertTrue(at >= 0)
                val shifted = readBe32(out, at + 12)
                assertTrue(shifted >= 0)
                assertTrue(shifted + 63 < out.size)
                assertEquals(0, out[shifted].toInt())
                assertEquals(63, out[shifted + 63].toInt())
                assertEquals("STCO_BLOB", Mp4Tags.readSessionBlob(dest))
            } finally {
                dest.delete()
            }
        }
    }

    @Test(timeout = 15_000) fun co64WithHugeClaimedCountAdjustsOnlyRealEntries() {
        val bytes = mp4WithChunkTable(co64 = true, claimedCount = Int.MAX_VALUE)
        withTemp(bytes) { src ->
            val dest = File.createTempFile("hostile_dest", ".m4a")
            try {
                assertTrue(Mp4Tags.write(src, dest, "CO64_BLOB", "T", null, null, null))
                val out = dest.readBytes()
                val at = indexOf(out, ascii("co64"))
                assertTrue(at >= 0)
                val shifted = readBe64(out, at + 12)
                assertTrue(shifted >= 0)
                assertTrue(shifted + 63 < out.size)
                assertEquals(0, out[shifted.toInt()].toInt())
                assertEquals(63, out[shifted.toInt() + 63].toInt())
            } finally {
                dest.delete()
            }
        }
    }

    @Test fun truncatedStcoAtEndOfMoovDoesNotAbortWrite() {
        // stco of size 12 (no entry count) as the very last bytes of moov: reading the count
        // would step past the buffer in the old code.
        val truncatedStco = be32(12) + ascii("stco") + be32(0)
        val trak = box("trak", box("mdia", box("minf", box("stbl", truncatedStco))))
        val moov = box("moov", trak)
        withTemp(concat(ftyp, moov, mdat)) { src ->
            val dest = File.createTempFile("hostile_dest", ".m4a")
            try {
                assertTrue(Mp4Tags.write(src, dest, "TRUNC_STCO_BLOB", "T", null, null, null))
                assertEquals("TRUNC_STCO_BLOB", Mp4Tags.readSessionBlob(dest))
            } finally {
                dest.delete()
            }
        }
    }

    @Test(timeout = 15_000) fun deeplyNestedContainersDoNotOverflowStack() {
        var inner: ByteArray = box("stbl", box("stco", be32(0) + be32(1) + be32(0)))
        repeat(5000) { inner = box("trak", inner) }
        val bytes = concat(ftyp, box("moov", inner), mdat)
        // Must terminate promptly; whether the hostile file is written or refused is not asserted.
        writeResult(bytes)
    }

    @Test(timeout = 15_000) fun zeroSizeChildBoxInsideMoovDoesNotHang() {
        val zeroChild = be32(0) + ascii("trak")
        val moov = box("moov", zeroChild + box("mvhd", ByteArray(8)))
        withTemp(concat(ftyp, moov, mdat)) { f ->
            assertNull(Mp4Tags.readSessionBlob(f))
        }
        writeResult(concat(ftyp, moov, mdat))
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
