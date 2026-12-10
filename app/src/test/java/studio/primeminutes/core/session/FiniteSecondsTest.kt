package studio.primeminutes.core.session

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import studio.primeminutes.core.events.TranscriptEvent

/**
 * The finite-second guard on utterance timestamps ([PrimeMinutesSession.finiteSeconds]):
 * positive infinity, negative infinity, NaN, negative absolute times and oversized finite
 * values are rejected on both the JSON write and read paths, while normal finite values
 * (and slightly negative relative token times) pass through unchanged.
 */
class FiniteSecondsTest {

    private fun utterance(
        start: Double = 1.5,
        end: Double = 2.25,
        tokenTimes: List<Double>? = null,
    ) = TranscriptEvent.Utterance(0, "hello", start, end, tokenTimes = tokenTimes)

    @Test
    fun finiteValuesPassThrough() {
        assertEquals(0.0, PrimeMinutesSession.finiteSeconds(0.0, "start"), 0.0)
        assertEquals(1.5, PrimeMinutesSession.finiteSeconds(1.5, "end"), 0.0)
        assertEquals(3661.25, PrimeMinutesSession.finiteSeconds(3661.25, "token_time"), 0.0)
        // The upper bound itself is in range.
        assertEquals(
            PrimeMinutesSession.MAX_UTTERANCE_SECONDS,
            PrimeMinutesSession.finiteSeconds(PrimeMinutesSession.MAX_UTTERANCE_SECONDS, "start"), 0.0,
        )
        // Slightly negative RELATIVE token times are legitimate (TokenTimes.relative).
        assertEquals(-0.02, PrimeMinutesSession.finiteSeconds(-0.02, "token_time", allowNegative = true), 0.0)
    }

    @Test
    fun nonFiniteValuesRejectedByGuard() {
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.finiteSeconds(Double.POSITIVE_INFINITY, "start")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.finiteSeconds(Double.NEGATIVE_INFINITY, "end")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.finiteSeconds(Double.NaN, "token_time")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.finiteSeconds(Double.NaN, "token_time", allowNegative = true)
        }
    }

    @Test
    fun negativeAbsoluteTimesRejectedButRelativeTokenTimesAccepted() {
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.finiteSeconds(-1.5, "start")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.finiteSeconds(-0.02, "start")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.finiteSeconds(-75.4, "end")
        }
        // Even allowNegative token times are bounded below.
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.finiteSeconds(-2_000_000.0, "token_time", allowNegative = true)
        }
    }

    @Test
    fun oversizedFiniteValuesRejectedByGuard() {
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.finiteSeconds(1_000_000.1, "start")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.finiteSeconds(1e300, "end")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.finiteSeconds(Double.MAX_VALUE, "start")
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.finiteSeconds(1e300, "token_time", allowNegative = true)
        }
    }

    @Test
    fun writePathRejectsNonFiniteNegativeAndOversized() {
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.utteranceToJson(utterance(start = Double.POSITIVE_INFINITY))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.utteranceToJson(utterance(end = Double.NEGATIVE_INFINITY))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.utteranceToJson(utterance(start = Double.NaN))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.utteranceToJson(utterance(start = -1.5))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.utteranceToJson(utterance(end = 1e300))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.utteranceToJson(utterance(tokenTimes = listOf(0.1, Double.NaN)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.utteranceToJson(utterance(tokenTimes = listOf(1e300)))
        }
    }

    @Test
    fun readPathRejectsNonFiniteNegativeAndOversized() {
        // 1e999 overflows to +/-infinity when parsed as a JSON number.
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.utteranceFromJson(JSONObject("""{"start":1e999,"end":2.0,"text":"x"}"""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.utteranceFromJson(JSONObject("""{"start":0.0,"end":-1e999,"text":"x"}"""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.utteranceFromJson(
                JSONObject("""{"start":0.0,"end":2.0,"text":"x","token_times":[0.1,1e999]}""")
            )
        }
        // String-encoded non-finite values (optDouble/getDouble parse them to NaN/+Inf/-Inf).
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.utteranceFromJson(JSONObject("""{"start":"NaN","end":2.0,"text":"x"}"""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.utteranceFromJson(JSONObject("""{"start":0.0,"end":"Infinity","text":"x"}"""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.utteranceFromJson(JSONObject("""{"start":0.0,"end":"-Infinity","text":"x"}"""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.utteranceFromJson(
                JSONObject("""{"start":0.0,"end":2.0,"text":"x","token_times":[0.1,"NaN"]}""")
            )
        }
        // Negative absolute times and oversized finite values (legal JSON numbers).
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.utteranceFromJson(JSONObject("""{"start":-1.5,"end":2.0,"text":"x"}"""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.utteranceFromJson(JSONObject("""{"start":0.0,"end":-75.4,"text":"x"}"""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.utteranceFromJson(JSONObject("""{"start":1e300,"end":2.0,"text":"x"}"""))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.utteranceFromJson(
                JSONObject("""{"start":0.0,"end":2.0,"text":"x","token_times":[1e300]}""")
            )
        }
    }

    @Test
    fun finiteUtteranceRoundTripsUnchanged() {
        val u = utterance(tokenTimes = listOf(-0.02, 0.1, 0.6))
        val back = PrimeMinutesSession.utteranceFromJson(PrimeMinutesSession.utteranceToJson(u), fallbackIndex = 0)
        assertEquals(1.5, back.startSec, 0.0)
        assertEquals(2.25, back.endSec, 0.0)
        assertEquals(listOf(-0.02, 0.1, 0.6), back.tokenTimes)
    }

    @Test
    fun lrcFormattingAndRejection() {
        assertEquals("[00:01.50]hello", PrimeMinutesSession.lrc(listOf(utterance(start = 1.5))))
        // Multi-hour timestamps via Long centiseconds: no 32-bit Int overflow.
        assertEquals("[62:05.00]hello", PrimeMinutesSession.lrc(listOf(utterance(start = 3725.0))))
        assertEquals(
            "[16666:40.00]hello",
            PrimeMinutesSession.lrc(listOf(utterance(start = PrimeMinutesSession.MAX_UTTERANCE_SECONDS))),
        )
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.lrc(listOf(utterance(start = Double.POSITIVE_INFINITY)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.lrc(listOf(utterance(start = Double.NaN)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.lrc(listOf(utterance(start = -1.5)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.lrc(listOf(utterance(start = 1e300)))
        }
    }
}
