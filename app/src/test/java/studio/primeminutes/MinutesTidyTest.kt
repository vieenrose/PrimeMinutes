package studio.primeminutes

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.models.ModelCard
import studio.primeminutes.core.reader.RestartGuard
import studio.primeminutes.core.reader.SpeakerRefs
import studio.primeminutes.core.reader.TitleLength
import studio.primeminutes.core.text.MinutesTidy

class MinutesTidyTest {
    private fun load(name: String): JSONObject =
        JSONObject(checkNotNull(javaClass.getResourceAsStream("/$name")).bufferedReader(Charsets.UTF_8).readText())

    @Test fun minutesTidyVectors() {
        val doc = load("minutes_tidy_vectors.json")
        val dedup = doc.getJSONArray("dedup")
        for (i in 0 until dedup.length()) {
            val v = dedup.getJSONObject(i)
            assertEquals(v.getString("name"), v.getString("out"), MinutesTidy.dedup(v.getString("in")))
        }
        val quotes = doc.getJSONArray("quotes")
        for (i in 0 until quotes.length()) {
            val v = quotes.getJSONObject(i)
            assertEquals(v.getString("name"), v.getString("out"), MinutesTidy.quotes(v.getString("in")))
        }
        val tw = doc.getJSONArray("twLexicon")
        for (i in 0 until tw.length()) {
            val v = tw.getJSONObject(i)
            assertEquals(v.getString("name"), v.getString("out"), MinutesTidy.twLexicon(v.getString("in")))
        }
        val rb = doc.getJSONArray("tsRollback")
        for (i in 0 until rb.length()) {
            val v = rb.getJSONObject(i)
            val c = RestartGuard.cutTsRollback(v.getString("in"), v.getInt("tStart"), v.getInt("tEnd"))
            assertEquals(v.getString("name") + " cut", v.getBoolean("cut"), c.reason != null)
            assertEquals(v.getString("name") + " out", v.getString("out"), c.text)
        }
    }

    @Test fun titleLengthVectors() {
        val doc = load("title_length_vectors.json")
        val units = doc.getJSONArray("units")
        for (i in 0 until units.length()) {
            val v = units.getJSONObject(i)
            assertEquals(v.getString("in"), v.getInt("units"), TitleLength.units(v.getString("in")))
        }
        val foreign = doc.getJSONArray("foreign")
        for (i in 0 until foreign.length()) {
            val v = foreign.getJSONObject(i)
            assertEquals(v.getString("in"), v.getBoolean("foreign"), TitleLength.hasForeign(v.getString("in")))
        }
        val st = doc.getJSONObject("step")
        val ctl = ModelCard.TitleCard.LengthCtl(
            eosFrom = st.getInt("eosFrom"),
            hardStop = st.getInt("hardStop"),
            boost = st.getJSONArray("boost").let { a -> (0 until a.length()).map { a.getDouble(it).toFloat() } },
            connectors = emptyList(),
            connectorPenalty = 6f,
        )
        val cases = st.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val got = TitleLength.step(ctl, c.getInt("units"))
            assertEquals("units=${c.getInt("units")} boost", c.getDouble("boost").toFloat(), got.eosBoost)
            assertEquals("units=${c.getInt("units")} stop", c.getBoolean("stop"), got.stop)
        }
        val fits = doc.getJSONArray("fitParticles")
        for (i in 0 until fits.length()) {
            val v = fits.getJSONObject(i)
            assertEquals(v.getString("in"), v.getString("out"), ModelCard.TitleCard.fit(v.getString("in"), v.getInt("max"), v.getInt("min")))
        }
        // Sanity: card parses script_ban + length_ctl cleanly.
        val rc2 = ModelCard.parse(checkNotNull(javaClass.getResourceAsStream("/model_cards/prime6-v2-rc2.json")).bufferedReader(Charsets.UTF_8).readText())
        assertTrue(rc2.title.scriptBan)
        assertEquals(26, rc2.title.maxChars)
        assertEquals(18, rc2.title.lengthCtl?.eosFrom)
        assertEquals(28, rc2.title.lengthCtl?.hardStop)
        assertFalse(TitleLength.hasForeign("・"))
    }

    @Test fun speakerNeutralVectors() {
        val doc = load("speaker_neutral_vectors.json")
        val cases = doc.getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val v = cases.getJSONObject(i)
            val nm = v.getJSONObject("names")
            val known = v.getJSONArray("known").let { a -> (0 until a.length()).map { a.getInt(it) }.toSet() }
            val got = SpeakerRefs.resolveNeutral(
                v.getString("in"),
                named = { id -> if (nm.has(id.toString())) nm.getString(id.toString()) else null },
                known = known,
            )
            assertEquals(v.getString("name"), v.getString("out"), got)
        }
    }
}
