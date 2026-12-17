package studio.primeminutes.core.models

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.llm.NativeSampler
import studio.primeminutes.core.reader.RestartGuard

/**
 * Production decoding parity for Prime6 v2 Option C (item 217): `temperature: 0` and `restart_guard: "v1"` read from
 * a card / sampler_profile.json, strictly opt-in — every shipped card reads exactly as before.
 */
class DecodingParityCardTest {
    private fun resource(path: String) = checkNotNull(javaClass.getResourceAsStream(path)).use { it.readBytes().toString(Charsets.UTF_8) }

    /** The published Prime6 sampler_profile.json (HF Prime6-2GB @ c740721f; byte-identical to Prime6-3.5GB @ 33c54830). */
    private val published = resource("/sampler_profile/prime6-2gb-c740721f.json")

    private fun cardJson(name: String) = JSONObject(resource("/model_cards/$name.json"))

    @Test fun shippedCardsKeepTheirSamplerAndNoGuard() {
        for (id in listOf(LlmRegistry.PRIME6_ID, LlmRegistry.PRIME6_2GB_ID)) {
            val c = LlmRegistry.byId(id).card
            assertEquals(0.7f, c.sampler.temp)
            assertTrue(c.sampler.chain)
            assertEquals(RestartGuard.Mode.NONE, c.onePass!!.restartGuard)
        }
        LlmRegistry.ASK_MODELS.forEach { assertEquals(null, it.card.onePass) }
        assertEquals(RestartGuard.Mode.NONE, LlmRegistry.byId(LlmRegistry.PRIME8_ID).card.onePass?.restartGuard ?: RestartGuard.Mode.NONE)
    }

    /** The published sampler_profile.json, read as a card `sampler` section, is the sampler the Prime6 cards carry. */
    @Test fun publishedSamplerProfileReadsAsThePrime6CardSampler() {
        val p = SamplerProfile.parse(JSONObject(published))
        assertEquals(LlmRegistry.byId(LlmRegistry.PRIME6_2GB_ID).card.sampler, p)
        assertEquals(LlmRegistry.byId(LlmRegistry.PRIME6_ID).card.sampler, p)
        assertEquals(null, RestartGuard.modeOf(JSONObject(published)))   // absent: off
    }

    @Test fun samplerProfileAtTemperatureZero() {
        val j = JSONObject(published).put("temperature", 0.0)
        val p = SamplerProfile.parse(j)
        assertEquals(0f, p.temp)
        // Everything else is kept: the penalties still apply before the (greedy) draw.
        assertEquals(1.05f, p.repeatPenalty); assertEquals(256, p.repeatLastN)
        assertEquals(0.8f, p.dryMultiplier); assertEquals(512, p.dryLastN); assertEquals(listOf("\n", ":", "\"", "*"), p.dryBreakers)
        assertEquals(30f, p.softcap); assertEquals(0.05f, p.minP); assertEquals(1024, p.historyPromptTail); assertTrue(p.chain)
        // The card key wins over the profile's: `temp` 0 next to `temperature` 0.7.
        assertEquals(0f, SamplerProfile.parse(JSONObject(published).put("temp", 0.0)).temp)
        // An order other than the engine's chain is refused, not silently reordered.
        assertThrows(IllegalStateException::class.java) {
            SamplerProfile.parse(JSONObject(published).put("order", org.json.JSONArray(listOf("temperature", "top_k", "sample"))))
        }
    }

    @Test fun restartGuardInSamplerProfileTopLevelOrMinLength() {
        assertEquals(RestartGuard.Mode.V1, RestartGuard.modeOf(JSONObject(published).put("restart_guard", "v1")))
        val nested = JSONObject(published).also { it.getJSONObject("min_length").put("restart_guard", "v1") }
        assertEquals(RestartGuard.Mode.V1, RestartGuard.modeOf(nested))
        assertEquals(RestartGuard.Mode.NONE, RestartGuard.modeOf(JSONObject(published).put("restart_guard", "none")))
    }

    /** [ModelCard.OnePassCard] with its meta regex as its pattern (a Regex has no value equality). */
    private fun same(o: ModelCard.OnePassCard) = o.copy(metaCut = null) to o.metaCut?.pattern

    /** A Prime6 card with T 0 and the guard, given in each place a card may carry it. */
    @Test fun optInCardParses() {
        fun parsed(edit: (JSONObject) -> Unit): ModelCard = ModelCard.parse(cardJson("prime6-2gb-v6").also(edit).toString())
        val t0 = parsed { it.getJSONObject("sampler").put("temp", 0.0) }
        assertEquals(0f, t0.sampler.temp)
        assertEquals(RestartGuard.Mode.NONE, t0.onePass!!.restartGuard)          // T 0 alone does not turn the guard on
        val base = LlmRegistry.byId(LlmRegistry.PRIME6_2GB_ID).card
        assertEquals(base.sampler.copy(temp = 0f), t0.sampler)
        assertEquals(same(base.onePass!!), same(t0.onePass!!))
        val variants = listOf<(JSONObject) -> Unit>(
            { it.getJSONObject("one_pass").put("restart_guard", "v1") },
            { it.getJSONObject("one_pass").put("min_length", JSONObject().put("restart_guard", "v1")) },
            { it.getJSONObject("sampler").put("restart_guard", "v1") },
            { it.getJSONObject("sampler").put("min_length", JSONObject().put("restart_guard", "v1")) },
        )
        for (v in variants) {
            val c = parsed { it.getJSONObject("sampler").put("temp", 0.0); v(it) }
            assertEquals(RestartGuard.Mode.V1, c.onePass!!.restartGuard)
            assertEquals(same(base.onePass!!.copy(restartGuard = RestartGuard.Mode.V1)), same(c.onePass!!))
        }
        // The one_pass section wins over the sampler's.
        assertEquals(RestartGuard.Mode.NONE, parsed {
            it.getJSONObject("one_pass").put("restart_guard", "none"); it.getJSONObject("sampler").put("restart_guard", "v1")
        }.onePass!!.restartGuard)
        // The whole published sampler_profile.json as the card's sampler section, with the guard at its top level.
        val verbatim = parsed { it.put("sampler", JSONObject(published).put("temperature", 0).put("restart_guard", "v1")) }
        assertEquals(0f, verbatim.sampler.temp)
        assertEquals(RestartGuard.Mode.V1, verbatim.onePass!!.restartGuard)
        assertThrows(IllegalStateException::class.java) { parsed { it.getJSONObject("one_pass").put("restart_guard", "v3") } }
    }

    /** T 0 reaches the engine as is (no floor, no fallback to the card's 0.7), with the v6 chain and its penalties. */
    @Test fun temperatureZeroReachesTheEngineUnclamped() {
        val p = SamplerProfile.parse(JSONObject(published).put("temperature", 0.0))
        val ns = NativeSampler.of(p, p.temp, p.seed, setOf(106, 1)) { s -> s.map { it.code + 1000 }.toIntArray() }
        assertEquals(0f, ns.f[0])
        assertArrayEquals(floatArrayOf(0f, 0.95f, 1.05f, 0.8f, 1.75f, 0.05f, 30f), ns.f, 0f)
        assertArrayEquals(intArrayOf(40, 1, 256, 2, 512, 1, 1024), ns.i)
        assertArrayEquals(intArrayOf(1, 106), ns.banIds)
        assertTrue(p.extended)   // the full sampler path (nativeGenerateEx), never the plain draw
    }
}
