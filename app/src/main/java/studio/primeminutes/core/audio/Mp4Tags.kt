package studio.primeminutes.core.audio

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * Minimal iTunes-style metadata reader/writer for MP4/M4A — the `.m4a` counterpart of [OggOpusTags].
 * Writes the session into `moov.udta.meta.ilst`: a freeform `----` atom (mean=studio.primeminutes,
 * name=PRIMEMINUTES) holds the gzip+base64 session blob, `©nam` the title, `©cmt` the summary, and `covr`
 * the cover JPEG — so Prime Minutes recovers the exact session AND ordinary players show title + cover art.
 *
 * The audio lives in `mdat`; adding metadata grows `moov` (which holds the sample-offset tables).
 * MediaMuxer writes `moov` BEFORE `mdat` (faststart) with only a tiny `free` pad, so [write] drops
 * the pad, rewrites `mdat` with an explicit size, and shifts every stco/co64 chunk offset by the
 * delta so playback stays valid. A moov that cannot be walked cleanly (truncated/corrupt children,
 * unshiftable chunk tables) makes [write] return false so the caller falls back to the playable
 * source file instead of a corrupt rewrite.
 */
object Mp4Tags {

    const val FIELD = "PRIMEMINUTES"
    private const val MEAN = "studio.primeminutes"
    /** Session files written before the rename to Prime Minutes: still read, never written. */
    private const val LEGACY_FIELD = "VOXSUM"
    private const val MAX_BLOB_CHARS = 32 * 1024 * 1024   // sanity bound on the freeform value
    private const val MAX_CONTAINER_DEPTH = 16            // real nesting is moov>trak>mdia>minf>stbl (5)
    private const val MAX_MOOV_BYTES = 64L * 1024 * 1024
    private const val MAX_COVER_BYTES = 16 * 1024 * 1024
    private val REPLACED_BOXES = setOf("ftyp", "moov", "free", "mdat")  // written/dropped explicitly in write()

    // iTunes text-tag fourccs begin with the byte 0xA9 ('©') — NOT ASCII; encoding it as ASCII would
    // corrupt it to '?', so players couldn't read the title/comment/lyrics.
    private val A9 = 0xA9.toByte()
    private fun fourcc(a: Char, b: Char, c: Char) = byteArrayOf(A9, a.code.toByte(), b.code.toByte(), c.code.toByte())

    private data class Box(val type: String, val offset: Long, val headerLen: Int, val size: Long) {
        val end get() = offset + size
        val contentOffset get() = offset + headerLen
    }

    /**
     * Inject the session metadata into [src]'s moov, writing the result to [dest]. Output layout is
     * always `ftyp + moov(+udta) + mdat`. MediaMuxer puts moov BEFORE mdat (faststart) with only a
     * tiny `free` pad, so adding sizeable metadata moves mdat — we drop the pad and shift every
     * stco/co64 chunk-offset by the delta so playback stays valid. moov is loaded in memory (small,
     * just tables); mdat is stream-copied (bounded memory for multi-hour audio).
     */
    fun write(
        src: File, dest: File,
        primeminutes: String?, title: String?, description: String?, coverJpeg: ByteArray?, lyrics: String? = null,
    ): Boolean = runCatching {
        RandomAccessFile(src, "r").use { raf ->
            val fileLen = raf.length()
            val top = topBoxes(raf, 0, fileLen)
            // The top-level walk must land exactly on EOF: a corrupt/trailing partial box means
            // this file's layout is not one we may rewrite (and an EOF-sized mdat must be last).
            if ((top.lastOrNull()?.end ?: -1L) != fileLen) return@use false
            // Classic single-movie containers only: extra ftyp/moov/mdat boxes would be silently
            // dropped by the rewrite below, and fragmented files (moof/sidx) address their media
            // through trun/tfhd tables this rewrite does not shift — refuse instead of emitting
            // a file that reports success but lost tracks or mispoints its chunk offsets. With
            // this check in place the firstOrNull lookups below are the only such boxes.
            if (top.count { it.type == "ftyp" } > 1 ||
                top.count { it.type == "moov" } != 1 ||
                top.count { it.type == "mdat" } != 1 ||
                top.any { it.type == "moof" || it.type == "sidx" }
            ) return@use false
            val ftyp = top.firstOrNull { it.type == "ftyp" }
            if (ftyp != null && ftyp.size > MAX_MOOV_BYTES) return@use false
            val moov = top.firstOrNull { it.type == "moov" } ?: return@use false
            val mdat = top.firstOrNull { it.type == "mdat" } ?: return@use false
            if (moov.size > MAX_MOOV_BYTES) return@use false

            val moovBytes = ByteArray(moov.size.toInt()).also { raf.seek(moov.offset); raf.readFully(it) }
            // moov children (after the 8-byte header). Drop two of them:
            //  - any pre-existing `udta` — we rebuild it with our tags;
            //  - the moov-level `meta` box — Android's MediaMuxer writes a QuickTime `mdta` meta there
            //    (just `com.android.version`) that is NOT a FullBox. Strict iTunes tag parsers
            //    (mutagen, TagLib, AVFoundation — i.e. what music players use) assume `meta` IS a
            //    FullBox, skip 4 bytes, then misread the `hdlr` size as garbage and abort the moov
            //    walk BEFORE reaching our `udta.meta.ilst` — so players showed none of our title /
            //    comment / lyrics / cover. FFmpeg is lenient and reads them, which masked this. We drop
            //    it (the android version string is non-essential); the moov shrinks and the stco/co64
            //    shift below stays correct.
            val children = ArrayList<ByteArray>()
            var preservedCover: ByteArray? = null
            run {
                var p = moov.headerLen
                while (moovBytes.size - p >= 8) {
                    val sz = be32(moovBytes, p)
                    if (sz < 8 || sz > moovBytes.size - p) return@use false
                    val childType = str(moovBytes, p + 4)
                    when (childType) {
                        "udta" -> if (preservedCover == null) {
                            preservedCover = extractCoverFromUdta(moovBytes.copyOfRange(p, p + sz))
                        }
                        "meta" -> Unit
                        else -> children.add(moovBytes.copyOfRange(p, p + sz))
                    }
                    p += sz
                }
                if (p != moovBytes.size) return@use false
            }
            // coverJpeg == null means "not specified" (session edits/re-saves): preserve any
            // cover the source already carries instead of stripping it with the dropped udta.
            val udta = buildUdta(primeminutes, title, description, coverJpeg ?: preservedCover, lyrics)
            val body = concat(children)
            val newMoovSizeLong = 8L + body.size.toLong() + udta.size.toLong()
            if (newMoovSizeLong > MAX_MOOV_BYTES) return@use false
            val newMoovSize = newMoovSizeLong.toInt()
            // mdat is rewritten below with an explicit size header; its content may therefore
            // start a few bytes later/earlier than in src (an EOF-sized or >4GB mdat gains a
            // largesize header). The shift is content-start to content-start, computed in Long
            // from the REWRITTEN header length, not the source one.
            val mdatPlan = planMdatRewrite(mdat.headerLen, mdat.size) ?: return@use false
            val shift = mdatContentDelta(ftyp?.size ?: 0L, newMoovSizeLong, mdatPlan, mdat.contentOffset)
            if (!adjustChunkOffsets(body, 0, body.size, shift)) return@use false
            val newMoov = be32(newMoovSize) + ascii("moov") + body + udta

            FileOutputStream(dest).use { out ->
                ftyp?.let { copyRange(raf, it.offset, it.size, out) }
                out.write(newMoov)
                // Explicit mdat header (never the raw s32==0 "to EOF" header: boxes written
                // after mdat below would otherwise be swallowed by it), then the payload. The
                // declared box size is the REWRITTEN total (new header + payload): upgrading an
                // 8-byte EOF header past 4GB to a 16-byte largesize header grows the box by 8.
                out.write(mdatHeader(mdatPlan))
                copyRange(raf, mdat.contentOffset, mdatPlan.payloadLen, out)
                // Preserve any OTHER top-level boxes, dropping the ones we've replaced/relocated:
                // ftyp + mdat (written above), the original moov (replaced by newMoov, and it may sit
                // AFTER mdat — MediaMuxer's layout varies by file), and the free pad (absorbed).
                for (b in top) if (b.type !in REPLACED_BOXES) copyRange(raf, b.offset, b.size, out)
            }
            // The `use` block's value IS the result: an early `return@use false` above (no moov/mdat,
            // oversized moov) must surface as failure. A discarded block value with an unconditional
            // `true` after the block silently reported success WITHOUT writing dest — the caller then
            // skipped its fallback copy and a library entry went DONE with no session file at all.
            true
        }
    }.getOrElse { android.util.Log.w("primeminutes-m4a", "mp4 tag write failed", it); dest.delete(); false }

    /**
     * How the source `mdat` box ([headerLen]-byte header, [size] bytes total) is rewritten:
     * an explicit-size box of [boxSize] bytes = [headerLen]-byte new header + [payloadLen]
     * payload bytes. Pure planning, split out so the >4GB header-upgrade arithmetic is unit
     * testable without a 4GB fixture. Null when the rewrite cannot be sized without wrapping.
     */
    internal data class MdatPlan(val headerLen: Int, val payloadLen: Long, val boxSize: Long)

    internal fun planMdatRewrite(headerLen: Int, size: Long): MdatPlan? {
        if ((headerLen != 8 && headerLen != 16) || size < headerLen) return null
        val payloadLen = size - headerLen
        val newHeaderLen = if (headerLen == 16 || size > 0xFFFFFFFFL) 16 else 8
        if (payloadLen > Long.MAX_VALUE - newHeaderLen) return null
        return MdatPlan(newHeaderLen, payloadLen, newHeaderLen.toLong() + payloadLen)
    }

    /** The explicit `mdat` header bytes for a [plan]: largesize form iff the new header is 16. */
    internal fun mdatHeader(plan: MdatPlan): ByteArray =
        if (plan.headerLen == 16) be32(1) + ascii("mdat") + be64(plan.boxSize)
        else be32(plan.boxSize.toInt()) + ascii("mdat")

    /**
     * Chunk-offset shift for a rewrite: the new mdat content offset in the output layout
     * `[ftyp][moov][mdat]` — `(ftypSize + newMoovSize + plan.headerLen)` — minus the source
     * mdat content offset. Uses the REWRITTEN header length, so an 8-to-16-byte upgrade past
     * 4GB shifts every chunk by the extra 8 bytes as well.
     */
    internal fun mdatContentDelta(ftypSize: Long, newMoovSize: Long, plan: MdatPlan, oldContentOffset: Long): Long =
        ftypSize + newMoovSize + plan.headerLen - oldContentOffset

    /**
     * Recurse the known container boxes and add [shift] to every stco (32-bit) / co64 (64-bit)
     * entry. Strict: any framing error, entry count the box cannot hold, offset that would wrap
     * its 32/64-bit range, or nesting past [MAX_CONTAINER_DEPTH] returns false so [write] can
     * refuse the rewrite instead of emitting unplayable chunk tables. All bounds are subtraction
     * (`sz > end - p`), never `p + sz`, so a hostile size cannot wrap signed Int/Long.
     */
    private fun adjustChunkOffsets(buf: ByteArray, start: Int, end: Int, shift: Long, depth: Int = 0): Boolean {
        if (depth > MAX_CONTAINER_DEPTH) return false
        var p = start
        while (end - p >= 8) {
            val sz = be32(buf, p)
            if (sz < 8 || sz > end - p) return false
            when (str(buf, p + 4)) {
                "stco" -> {
                    if (sz < 16) return false   // version/flags + entry count must fit inside the box
                    val count = be32(buf, p + 12).toLong() and 0xFFFFFFFFL
                    if (count > ((sz - 16) / 4).toLong()) return false
                    var e = p + 16
                    repeat(count.toInt()) {
                        val shifted = (be32(buf, e).toLong() and 0xFFFFFFFFL) + shift
                        if (shifted < 0L || shifted > 0xFFFFFFFFL) return false
                        putBe32(buf, e, shifted.toInt()); e += 4
                    }
                }
                "co64" -> {
                    if (sz < 16) return false
                    val count = be32(buf, p + 12).toLong() and 0xFFFFFFFFL
                    if (count > ((sz - 16) / 8).toLong()) return false
                    val mag = if (shift == Long.MIN_VALUE) (1UL shl 63) else kotlin.math.abs(shift).toULong()
                    var e = p + 16
                    repeat(count.toInt()) {
                        val u = be64(buf, e).toULong()
                        val shifted = if (shift >= 0L) {
                            if (u > ULong.MAX_VALUE - mag) return false
                            u + mag
                        } else {
                            if (u < mag) return false
                            u - mag
                        }
                        putBe64(buf, e, shifted.toLong()); e += 8
                    }
                }
                "moov", "trak", "mdia", "minf", "stbl", "edts" -> {
                    if (depth >= MAX_CONTAINER_DEPTH) return false
                    if (!adjustChunkOffsets(buf, p + 8, p + sz, shift, depth + 1)) return false
                }
            }
            p += sz
        }
        return p == end
    }

    /**
     * Best-effort: the `covr` payload inside one dropped `udta` box (in-memory slice), or null.
     * Tolerant of corrupt inner framing (just yields null) — cover preservation must never
     * make an otherwise-valid rewrite fail. Subtraction bounds throughout.
     */
    private fun extractCoverFromUdta(udta: ByteArray): ByteArray? {
        fun childRange(buf: ByteArray, start: Int, end: Int, want: String): IntRange? {
            var q = start
            while (end - q >= 8) {
                val sz = be32(buf, q)
                if (sz < 8 || sz > end - q) return null
                if (str(buf, q + 4) == want) return q until q + sz
                q += sz
            }
            return null
        }
        val meta = childRange(udta, 8, udta.size, "meta") ?: return null
        // FullBox meta (version/flags == 0 with room for vf + a child header) vs bare QuickTime.
        val metaStart = if (meta.last - meta.first >= 12 && be32(udta, meta.first + 8) == 0) meta.first + 12 else meta.first + 8
        val ilst = childRange(udta, metaStart, meta.last + 1, "ilst") ?: return null
        val covr = childRange(udta, ilst.first + 8, ilst.last + 1, "covr") ?: return null
        val data = childRange(udta, covr.first + 8, covr.last + 1, "data") ?: return null
        if (data.last - data.first + 1 < 16) return null
        return udta.copyOfRange(data.first + 16, data.last + 1)
    }

    /** The freeform PRIMEMINUTES session blob, or null if absent. */
    fun readSessionBlob(file: File): String? = readFreeform(file)?.toString(Charsets.UTF_8)

    /** The embedded cover art (covr), or null. Capped at [MAX_COVER_BYTES]. */
    fun readCover(file: File): ByteArray? =
        readIlstData(file, "covr")?.takeIf { it.size <= MAX_COVER_BYTES }

    private fun buildUdta(primeminutes: String?, title: String?, description: String?, coverJpeg: ByteArray?, lyrics: String?): ByteArray {
        val items = ArrayList<ByteArray>()
        title?.takeIf { it.isNotBlank() }?.let { items.add(box(fourcc('n', 'a', 'm'), textData(it))) }
        description?.takeIf { it.isNotBlank() }?.let { items.add(box(fourcc('c', 'm', 't'), textData(it))) }
        lyrics?.takeIf { it.isNotBlank() }?.let { items.add(box(fourcc('l', 'y', 'r'), textData(it))) }
        // 14 = PNG, 13 = JPEG (iTunes covr data types): label what the bytes actually are.
        coverJpeg?.let { items.add(box("covr", data(if (isPng(it)) 14 else 13, it))) }
        primeminutes?.let { items.add(freeform(MEAN, FIELD, textData(it))) }
        val ilst = box("ilst", concat(items))
        val hdlr = box("hdlr", be32(0) + be32(0) + ascii("mdir") + be32(0) + be32(0) + be32(0) + byteArrayOf(0))
        val meta = box("meta", be32(0) + hdlr + ilst)                          // meta is a FullBox
        return box("udta", meta)
    }

    private fun isPng(b: ByteArray): Boolean =
        b.size >= 4 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()

    private fun textData(s: String) = data(1, s.toByteArray(Charsets.UTF_8))    // 1 = UTF-8
    private fun data(type: Int, value: ByteArray) = box("data", be32(type) + be32(0) + value)
    private fun freeform(mean: String, name: String, dataAtom: ByteArray) =
        box("----", box("mean", be32(0) + ascii(mean)), box("name", be32(0) + ascii(name)), dataAtom)

    // --- reading --------------------------------------------------------------------------------

    private fun readFreeform(file: File): ByteArray? = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            for (ilst in ilstPayloads(raf)) {
                var p = 0
                while (ilst.size - p >= 8) {
                    val sz = be32(ilst, p); if (sz < 8 || sz > ilst.size - p) break
                    val itemEnd = p + sz
                    if (str(ilst, p + 4) == "----") {
                        // parse mean/name/data inside this item
                        var q = p + 8; var mean: String? = null; var name: String? = null; var value: ByteArray? = null
                        while (itemEnd - q >= 8) {
                            val isz = be32(ilst, q); if (isz < 8 || isz > itemEnd - q) break
                            when (str(ilst, q + 4)) {
                                // 'mean'/'name' need their 4-byte FullBox prefix inside the box;
                                // 'data' needs type+locale (8 more) — a hostile tiny atom must
                                // not read/copy past it.
                                "mean" -> if (isz >= 12) mean = String(ilst, q + 12, isz - 12, Charsets.UTF_8)
                                "name" -> if (isz >= 12) name = String(ilst, q + 12, isz - 12, Charsets.UTF_8)
                                "data" -> if (isz >= 16) value = ilst.copyOfRange(q + 16, q + isz)   // skip 4 type + 4 locale
                            }
                            q += isz
                        }
                        val meanOk = mean == null || mean == MEAN || mean == "studio.voxsum"
                        if (meanOk && (name == FIELD || name == LEGACY_FIELD) && value != null && value.size <= MAX_BLOB_CHARS) return value
                    }
                    p += sz
                }
            }
            null
        }
    }.getOrNull()

    private fun readIlstData(file: File, key: String): ByteArray? = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            for (ilst in ilstPayloads(raf)) {
                var p = 0
                while (ilst.size - p >= 8) {
                    val sz = be32(ilst, p); if (sz < 8 || sz > ilst.size - p) break
                    val itemEnd = p + sz
                    if (str(ilst, p + 4) == key) {
                        // Walk ALL child atoms of the item to find 'data' (not just the first):
                        // [size]['data'][4 type][4 locale][value]. Bounds are subtraction-based;
                        // a data size wider than the item (incl. >= 2GB unsigned) is skipped.
                        var q = p + 8
                        while (itemEnd - q >= 8) {
                            val dsz = be32(ilst, q)
                            if (dsz < 8 || dsz > itemEnd - q) break
                            if (str(ilst, q + 4) == "data" && dsz >= 16) {
                                if (key == "covr" && dsz - 16 > MAX_COVER_BYTES) break
                                return ilst.copyOfRange(q + 16, q + dsz)
                            }
                            q += dsz
                        }
                    }
                    p += sz
                }
            }
            null
        }
    }.getOrNull()

    /**
     * The payloads of every `moov.udta.meta.ilst` in the file (a container may carry several
     * udta boxes — an encoder/chapter udta first must not hide the tags udta). Each payload is
     * capped: moov at most [MAX_MOOV_BYTES], each ilst payload likewise, and the total kept
     * likewise, so no allocation is ever made against a merely-claimed size.
     */
    private fun ilstPayloads(raf: RandomAccessFile): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val moov = topBoxes(raf, 0, raf.length()).firstOrNull { it.type == "moov" } ?: return out
        if (moov.size > MAX_MOOV_BYTES) return out
        var total = 0L
        for (udta in childBoxes(raf, moov, "udta")) {
            for (meta in childBoxes(raf, udta, "meta")) {
                // FullBox meta (ISO BMFF): children start 4 bytes (version/flags) after the
                // header, and only when version/flags == 0 and there is room for vf + a child
                // header. Otherwise it is a bare QuickTime meta: children at the content offset.
                // Probing +4 unconditionally would reinterpret a bare meta's first child size
                // as a version and could walk arbitrary offsets in a large file.
                val metaPayload = meta.size - meta.headerLen
                var ilst: Box? = null
                if (metaPayload >= 12L) {
                    raf.seek(meta.contentOffset)
                    if (raf.readInt() == 0) ilst = childBoxFrom(raf, meta.contentOffset + 4, meta.end, "ilst")
                }
                if (ilst == null) ilst = childBoxFrom(raf, meta.contentOffset, meta.end, "ilst")
                if (ilst == null) continue
                val payloadLen = ilst.size - ilst.headerLen
                if (payloadLen < 0L || payloadLen > MAX_MOOV_BYTES || total + payloadLen > MAX_MOOV_BYTES) continue
                if (ilst.end > raf.length()) continue
                out.add(ByteArray(payloadLen.toInt()).also { raf.seek(ilst.contentOffset); raf.readFully(it) })
                total += payloadLen
            }
        }
        return out
    }

    // --- box parsing ----------------------------------------------------------------------------

    private fun topBoxes(raf: RandomAccessFile, start: Long, end: Long): List<Box> {
        val out = ArrayList<Box>()
        var pos = start
        while (end - pos >= 8) {
            // boxAt validates against [end] by subtraction: a box smaller than its own header
            // or claiming past the container/file end simply is not returned.
            val b = boxAt(raf, pos, end) ?: break
            out.add(b)
            pos = b.end
        }
        return out
    }

    /** All direct children of [parent] of the given type, in file order. */
    private fun childBoxes(raf: RandomAccessFile, parent: Box, type: String): List<Box> {
        val out = ArrayList<Box>()
        var pos = parent.contentOffset
        while (parent.end - pos >= 8) {
            val b = boxAt(raf, pos, parent.end) ?: break
            if (b.type == type) out.add(b)
            pos = b.end
        }
        return out
    }

    private fun childBoxFrom(raf: RandomAccessFile, start: Long, end: Long, type: String): Box? {
        var pos = start
        while (end - pos >= 8) {
            val b = boxAt(raf, pos, end) ?: return null
            if (b.type == type) return b
            pos = b.end
        }
        return null
    }

    /**
     * Read one box header at [pos], validated against [limit] (container or file end) by
     * subtraction — never `pos + size` — so a largesize near Long.MAX_VALUE at pos > 0 cannot
     * wrap `end` negative and slip past the bounds guards. 32-bit size (or 64-bit when
     * size==1); size==0 extends to [limit].
     */
    private fun boxAt(raf: RandomAccessFile, pos: Long, limit: Long): Box? {
        if (pos < 0L || limit - pos < 8L) return null
        raf.seek(pos)
        val hdr = ByteArray(8)
        if (raf.read(hdr) != 8) return null
        val s32 = be32(hdr, 0)
        val type = String(hdr, 4, 4, Charsets.US_ASCII)
        val (headerLen, size) = when {
            s32 == 1 -> {                       // 64-bit largesize follows the header
                if (limit - pos < 16L) return null
                val big = ByteArray(8); if (raf.read(big) != 8) return null
                var v = 0L; for (x in big) v = (v shl 8) or (x.toLong() and 0xFF)
                if (v < 16L) return null        // largesize must at least cover its own 16-byte header (negative rejected too)
                16 to v
            }
            s32 == 0 -> 8 to (limit - pos)      // extends to the limit (EOF at top level)
            // The 32-bit size is UNSIGNED: >= 2GB must not become a negative Long.
            else -> 8 to (s32.toLong() and 0xFFFFFFFFL)
        }
        if (size < headerLen || size > limit - pos) return null
        return Box(type, pos, headerLen, size)
    }

    // --- byte helpers ---------------------------------------------------------------------------

    private fun box(type: String, vararg payloads: ByteArray): ByteArray = box(ascii(type), *payloads)

    private fun box(type: ByteArray, vararg payloads: ByteArray): ByteArray {
        val body = concat(payloads.toList())
        return be32(8 + body.size) + type + body   // [type] is exactly 4 bytes
    }

    private fun concat(parts: List<ByteArray>): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total); var o = 0
        for (p in parts) { System.arraycopy(p, 0, out, o, p.size); o += p.size }
        return out
    }

    private fun be32(v: Int): ByteArray =
        byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    private fun be64(v: Long): ByteArray = ByteArray(8) { i -> (v ushr (56 - 8 * i)).toByte() }

    private fun ascii(s: String): ByteArray = s.toByteArray(Charsets.US_ASCII)
    private fun be32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)
    private fun be64(b: ByteArray, o: Int): Long { var v = 0L; for (i in 0 until 8) v = (v shl 8) or (b[o + i].toLong() and 0xFF); return v }
    private fun putBe32(b: ByteArray, o: Int, v: Int) {
        b[o] = (v ushr 24).toByte(); b[o + 1] = (v ushr 16).toByte(); b[o + 2] = (v ushr 8).toByte(); b[o + 3] = v.toByte()
    }
    private fun putBe64(b: ByteArray, o: Int, v: Long) { for (i in 0 until 8) b[o + i] = (v ushr (56 - 8 * i)).toByte() }
    private fun str(b: ByteArray, o: Int): String = String(b, o, 4, Charsets.US_ASCII)

    private fun copyRange(raf: RandomAccessFile, offset: Long, size: Long, out: FileOutputStream) {
        raf.seek(offset)
        val buf = ByteArray(1 shl 16)
        var left = size
        while (left > 0) {
            val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n <= 0) break
            out.write(buf, 0, n); left -= n
        }
    }
}
