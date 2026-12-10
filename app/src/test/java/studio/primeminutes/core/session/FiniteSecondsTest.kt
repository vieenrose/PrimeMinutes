package studio.primeminutes.core.session

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import studio.primeminutes.core.events.TranscriptEvent

/**
 * The finite-second guard on utterance timestamps ([PrimeMinutesSession.finiteSeconds]):
 * positive infinity, negative infinity and NaN are rejected on both the JSON write and read
 * paths, while normal finite values pass through unchanged.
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
    }

    @Test
    fun writePathRejectsNonFiniteStartEndAndTokenTimes() {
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
            PrimeMinutesSession.utteranceToJson(utterance(tokenTimes = listOf(0.1, Double.NaN)))
        }
    }

    @Test
    fun readPathRejectsNonFiniteStartEndAndTokenTimes() {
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
    }

    @Test
    fun finiteUtteranceRoundTripsUnchanged() {
        val u = utterance(tokenTimes = listOf(0.1, 0.6))
        val back = PrimeMinutesSession.utteranceFromJson(PrimeMinutesSession.utteranceToJson(u), fallbackIndex = 0)
        assertEquals(1.5, back.startSec, 0.0)
        assertEquals(2.25, back.endSec, 0.0)
        assertEquals(listOf(0.1, 0.6), back.tokenTimes)
    }

    @Test
    fun lrcRejectsNonFiniteStart() {
        assertThrows(IllegalArgumentException::class.java) {
            PrimeMinutesSession.lrc(listOf(utterance(start = Double.POSITIVE_INFINITY)))
        }
        assertEquals("[00:01.50]hello", PrimeMinutesSession.lrc(listOf(utterance(start = 1.5))))
    }
}
