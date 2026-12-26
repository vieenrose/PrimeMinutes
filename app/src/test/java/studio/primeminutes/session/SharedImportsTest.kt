package studio.primeminutes.session

import android.content.Context
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import studio.primeminutes.core.audio.ImportRecovery
import studio.primeminutes.core.library.SessionLibrary
import studio.primeminutes.ui.RecoveryNotice
import java.io.File

/** A shared file beside an interrupted import: what a yes, a no and a kill leave behind. */
@RunWith(RobolectricTestRunner::class)
class SharedImportsTest {
    private val ctx: Context by lazy { RuntimeEnvironment.getApplication() }
    private val offers = ArrayList<RecoveryNotice>()
    private val imports by lazy { SharedImports(ctx, offers) }
    private val audio get() = File(ctx.filesDir, "audio")

    @Before @After fun clean() {
        audio.deleteRecursively()
        ImportRecovery.clear(ctx)
        ImportRecovery.askedPath(ctx)?.let { ImportRecovery.discard(ctx, File(it)) }
    }

    private fun shared(name: String, content: String = name) =
        SharedImport(File(audio.apply { mkdirs() }, "shared_$name").apply { writeText(content) }, "$name.m4a")

    /** An import a kill interrupted, with its saved progress, as the launch offers it. */
    private fun interrupted(name: String, content: String = name): SharedImport = shared(name, content).also {
        ImportRecovery.markStarted(ctx, it.copy, it.name)
        ImportRecovery.saveProgress(ctx, it.copy, SessionLibrary.Progress("fp", emptyList(), 60.0, false, ""))
        offers += RecoveryNotice(it.name, copy = it.copy)
    }

    private fun assertStillOffered(old: SharedImport) {
        assertEquals(old.copy to old.name, ImportRecovery.pending(ctx))
        assertNotNull("its progress", ImportRecovery.loadProgress(ctx, old.copy))
        assertEquals(listOf(old.copy), offers.map { it.copy })
        assertTrue(old.copy.exists())
    }

    @Test fun aNoLeavesTheInterruptedImportAndNoCopy() = runBlocking {
        for (content in listOf("same", "other")) {
            clean(); offers.clear()
            val old = interrupted("old", "same"); val new = shared("new", content)
            imports.launchRecovered()
            imports.arrived(new)
            imports.decline(new)
            assertFalse(new.copy.exists())
            assertNull(ImportRecovery.askedPath(ctx))
            assertStillOffered(old)
        }
    }

    /** Something else started behind the model question: the user is asked, and may still say no. */
    @Test fun anImportThatMayNotStartYetLeavesTheOffer() = runBlocking {
        val old = interrupted("old", "same"); val new = shared("new", "same")
        imports.launchRecovered()
        imports.arrived(new)
        assertFalse(imports.start(new, mayStart = { false }) { error("launched") })
        imports.decline(new)
        assertStillOffered(old)
    }

    @Test fun aKillDuringTheQuestionKeepsBothFiles() = runBlocking {
        val old = interrupted("old"); val new = shared("new")
        imports.launchRecovered()
        imports.arrived(new)
        // The next launch: both survive the sweep, the interrupted one comes first, then the other.
        studio.primeminutes.reclaimAudioTemps(ctx)
        assertTrue(old.copy.exists() && new.copy.exists())
        assertEquals(old.copy to old.name, ImportRecovery.pending(ctx))
        ImportRecovery.clearOwn(ctx, old.copy)
        assertEquals(new.copy to new.name, ImportRecovery.pending(ctx))
        assertEquals("now an interrupted import like any other", new.copy.absolutePath, ImportRecovery.keptPath(ctx))
        assertNull(ImportRecovery.askedPath(ctx))
    }

    @Test fun aKillDuringTheQuestionOffersTheSameFileOnce() = runBlocking {
        val old = interrupted("old", "same"); val new = shared("new", "same")
        imports.launchRecovered()
        imports.arrived(new)
        assertEquals(old.copy to old.name, ImportRecovery.pending(ctx))
        assertFalse(new.copy.exists())
        assertNull(ImportRecovery.askedPath(ctx))
    }

    @Test fun theOldOfferIsGoneWhenTheImportIsLaunched() = runBlocking {
        val old = interrupted("old", "same"); val new = shared("new", "same")
        imports.launchRecovered()
        imports.arrived(new)
        var launched = 0
        assertTrue(imports.start(new, mayStart = { true }) {
            launched++
            assertTrue(offers.isEmpty())
            assertFalse(old.copy.exists())
            assertEquals("the pipeline saves its progress under it", new.copy.absolutePath, ImportRecovery.keptPath(ctx))
        })
        assertEquals(1, launched)
        assertEquals(new.name, ImportRecovery.nameOf(ctx, new.copy))
        assertTrue(new.copy.exists())
    }

    /** Taken up while the two files were compared: its copy is in use. */
    @Test fun anOfferTakenUpMeanwhileKeepsItsCopy() = runBlocking {
        val old = interrupted("old", "same"); val new = shared("new", "same")
        imports.launchRecovered()
        imports.arrived(new)
        imports.start(new, mayStart = { offers.clear(); true }) {}
        assertTrue(old.copy.exists())
    }

    /** Launch recovery reads the markers after the file came: it must not find that file in them. */
    @Test fun aFileSharedAtLaunchWaitsForTheOffers() = runBlocking {
        val new = shared("new", "same")
        val coming = launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { imports.arrived(new) }
        kotlinx.coroutines.delay(100)
        assertNull("not offered as interrupted", ImportRecovery.pending(ctx))
        val old = interrupted("old", "same")
        imports.launchRecovered()
        coming.join()
        imports.start(new, mayStart = { true }) {}
        assertTrue(offers.isEmpty())
        assertFalse(old.copy.exists())
        assertTrue(new.copy.exists())
    }

    @Test fun withoutAnOfferTheImportStartsAtOnce() = runBlocking {
        val new = shared("new")
        var launched = false
        launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { imports.start(new, mayStart = { true }) { launched = true } }
        assertTrue("before the first suspension", launched)
    }

    /** A second share during the question: the first file can no longer be answered for. */
    @Test fun aSecondShareDuringTheQuestionTakesTheFirstCopyAway() = runBlocking {
        val old = interrupted("old"); val first = shared("first"); val second = shared("second")
        imports.launchRecovered()
        imports.arrived(first); imports.ask(first)
        imports.arrived(second); imports.ask(second)
        assertFalse(first.copy.exists())
        assertTrue(second.copy.exists())
        assertEquals(second.copy.absolutePath, ImportRecovery.askedPath(ctx))
        assertStillOffered(old)
        assertFalse("a late tap on the first question", imports.answered(first))
        assertEquals(second, imports.asking)
        assertTrue(imports.answered(second))
        assertFalse("a second tap", imports.answered(second))
    }

    /** Agreed to, the first file is being imported, or on its way there: a later share leaves it alone. */
    @Test fun aSecondShareLeavesAnAgreedImportAlone() = runBlocking {
        val first = shared("first"); val second = shared("second")
        imports.launchRecovered()
        imports.arrived(first); imports.ask(first)
        assertTrue(imports.answered(first))
        imports.arrived(second); imports.ask(second)
        assertTrue(first.copy.exists())
        assertTrue(imports.start(first, mayStart = { true }) {})
        imports.decline(first)
        assertTrue("in use", first.copy.exists())
        assertEquals(first.copy.absolutePath, ImportRecovery.keptPath(ctx))
        assertTrue(second.copy.exists())
    }

    /** Android 8 gives file times in whole seconds: a file written after the launch can seem older than it. */
    @Test fun theSweepLeavesAFileWhoseTimeWasCutToTheSecond() {
        val fresh = shared("fresh"); val stale = shared("stale")
        fresh.copy.setLastModified(2_000_000L); stale.copy.setLastModified(1_999_000L)
        studio.primeminutes.reclaimAudioTemps(ctx, before = 2_000_650L)
        assertTrue(fresh.copy.exists())
        assertFalse(stale.copy.exists())
    }

    /** The launch sweep runs beside the copy of a file shared at launch. */
    @Test fun theSweepLeavesWhatCameSinceTheLaunch() {
        val stale = shared("stale"); val fresh = shared("fresh")
        stale.copy.setLastModified(1_000_000L)
        studio.primeminutes.reclaimAudioTemps(ctx, before = 2_000_000L)
        assertFalse(stale.copy.exists())
        assertTrue(fresh.copy.exists())
    }
}
