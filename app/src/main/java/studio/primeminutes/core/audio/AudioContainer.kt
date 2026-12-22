package studio.primeminutes.core.audio

/** The container of a kept import copy, which is stored without an extension: what to name it and
 *  declare it as when the original file is handed back. */
object AudioContainer {
    data class Type(val ext: String, val mime: String)

    /** Bytes [sniff] looks at. */
    const val HEADER = 12

    /** From the first bytes of the file, or null when unknown. */
    fun sniff(head: ByteArray): Type? {
        fun at(i: Int, s: String) = head.size >= i + s.length && s.indices.all { head[i + it] == s[it].code.toByte() }
        fun byte(i: Int) = if (i < head.size) head[i].toInt() and 0xFF else -1
        return when {
            at(0, "RIFF") && at(8, "WAVE") -> Type("wav", "audio/wav")
            at(4, "ftypM4A") -> Type("m4a", "audio/mp4")
            at(4, "ftyp3gp") -> Type("3gp", "video/3gpp")
            at(4, "ftyp") -> Type("mp4", "video/mp4")
            at(0, "OggS") -> Type("ogg", "audio/ogg")
            at(0, "fLaC") -> Type("flac", "audio/flac")
            at(0, "#!AMR") -> Type("amr", "audio/amr")
            at(0, "caff") -> Type("caf", "audio/x-caf")
            byte(0) == 0x1A && byte(1) == 0x45 && byte(2) == 0xDF && byte(3) == 0xA3 -> Type("webm", "video/webm")
            at(0, "ID3") -> Type("mp3", "audio/mpeg")
            // MPEG frame sync: layer bits 00 is ADTS AAC, else an MP3 frame.
            byte(0) == 0xFF && byte(1) and 0xF6 == 0xF0 -> Type("aac", "audio/aac")
            byte(0) == 0xFF && byte(1) and 0xE0 == 0xE0 -> Type("mp3", "audio/mpeg")
            else -> null
        }
    }

    /** [name] with [type]'s extension, once. */
    fun fileName(name: String, type: Type?): String =
        if (type == null || name.endsWith(".${type.ext}", ignoreCase = true)) name else "$name.${type.ext}"
}
