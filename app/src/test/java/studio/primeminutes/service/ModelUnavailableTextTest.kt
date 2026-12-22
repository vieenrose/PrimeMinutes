package studio.primeminutes.service

import android.content.Context
import android.content.res.Resources
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.R
import studio.primeminutes.core.config.TranscriptionConfig
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.models.ModelManager
import studio.primeminutes.core.models.SizeFormat
import studio.primeminutes.core.models.failureText
import studio.primeminutes.session.SessionEnv
import studio.primeminutes.session.SessionReducer
import studio.primeminutes.session.SessionStrings
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** A full disk reaches the status line in the user's language, never as the exception's message. */
@RunWith(RobolectricTestRunner::class)
@Suppress("DEPRECATION")
class ModelUnavailableTextTest {
    private val full = ModelManager.InsufficientStorage(2_000_000_000L, 1_000L, "Prime6")

    @Before fun setUp() = RunRegistry.resetForTest()

    /** The app's real strings of [dir], read from the XML (unit tests run without merged resources). */
    private fun strings(dir: String): Map<Int, String> {
        val xml = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/$dir/strings.xml"))
        val nodes = xml.getElementsByTagName("string")
        val byName = (0 until nodes.length).associate { i ->
            nodes.item(i).attributes.getNamedItem("name").nodeValue to nodes.item(i).textContent.replace("\\'", "'")
        }
        return R.string::class.java.fields.mapNotNull { f -> byName[f.name]?.let { f.getInt(null) to it } }.toMap()
    }

    private fun localized(dir: String): Context {
        val base: Context = ApplicationProvider.getApplicationContext()
        val s = strings(dir)
        val res = object : Resources(base.assets, base.resources.displayMetrics, base.resources.configuration) {
            override fun getString(id: Int) = s.getValue(id)
            override fun getString(id: Int, vararg formatArgs: Any?) = s.getValue(id).format(*formatArgs)
            override fun getText(id: Int): CharSequence = s.getValue(id)
        }
        return object : android.content.ContextWrapper(base) {
            override fun getResources(): Resources = res
            override fun getApplicationContext(): Context = this
        }
    }

    private fun expected(res: Resources) =
        res.getString(R.string.storage_insufficient, "Prime6", SizeFormat.bytes(2_000_000_000L), SizeFormat.bytes(1_000L))

    private val locales = listOf("values", "values-zh-rTW", "values-zh-rCN")

    /** The pipeline's path: the service's Failed event, folded into the session screen's status. */
    @Test fun aFailedRunNamesTheMissingSpaceInEveryLanguage() {
        for (dir in locales) {
            val res = localized(dir).resources
            val strings = object : SessionStrings {
                override fun str(id: Int, vararg args: Any) = res.getString(id, *args)
                override fun plural(id: Int, n: Int, vararg args: Any) = "$n"
            }
            val env = SessionEnv(strings, File("/data/lib"))
            val s = SessionReducer.launchAudio(SessionReducer.initial(TranscriptionConfig(), strings), env, Uri.parse("content://x/a.mp3")).state
            val status = SessionReducer.onEvent(s, env, s.sessionGen, TranscriptEvent.Failed(failureText(full, res)), null).state.status
            assertEquals(dir, res.getString(R.string.status_error, expected(res)), status)
            assertFalse(status, status.contains("insufficient storage for"))
        }
    }

    /** The reader's path: pass 2 and the live reader. */
    @Test fun aFailedReadNamesTheMissingSpaceInEveryLanguage() {
        locales.forEachIndexed { gen, dir ->
            val ctx = localized(dir)
            val reader = inertReader(ctx)
            reader.readFailed(reader.ReadTask(gen, null, withTitle = false), full)
            val status = RunRegistry.attach().sessions.getValue(gen).filterIsInstance<TranscriptEvent.Status>().single().message
            assertTrue(status, status.contains(expected(ctx.resources)))
            assertFalse(status, status.contains("insufficient storage for"))
        }
    }
}
