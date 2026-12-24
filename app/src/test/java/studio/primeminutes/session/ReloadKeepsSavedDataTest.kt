package studio.primeminutes.session

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.core.audio.Mp4Tags
import studio.primeminutes.core.config.TranscriptionConfig
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.core.library.SessionLibrary
import studio.primeminutes.core.llm.MeetingNotes
import studio.primeminutes.core.session.PrimeMinutesSession
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream

/** A meeting reloaded onto the open screen, edited and saved, keeps everything its file held. */
@RunWith(RobolectricTestRunner::class)
class ReloadKeepsSavedDataTest {
    private lateinit var ctx: Context
    private val strings = object : SessionStrings {
        override fun str(id: Int, vararg args: Any) = "#$id"
        override fun plural(id: Int, n: Int, vararg args: Any) = "#$id:$n"
    }

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        SessionLibrary.root(ctx).deleteRecursively()
    }
    @After fun tearDown() { SessionLibrary.root(ctx).deleteRecursively() }

    private val notes = MeetingNotes("Weekly", listOf("point"), listOf("ship it"), listOf("Ann: notes"), emptyList(), emptyList()).render()

    private fun be32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun box(type: String, body: ByteArray) = be32(8 + body.size) + type.toByteArray(Charsets.US_ASCII) + body

    /** A processed entry whose session.m4a (a minimal mp4) embeds [c]. */
    private fun entry(c: SessionLibrary.Content): SessionLibrary.Entry {
        val wav = File(ctx.cacheDir, "cap.wav").apply { parentFile?.mkdirs(); writeBytes(ByteArray(44)) }
        val e = SessionLibrary.promoteRecording(ctx, wav, 10)!!
        val ftyp = box("ftyp", "M4A ".toByteArray(Charsets.US_ASCII) + be32(0) + "isom".toByteArray(Charsets.US_ASCII))
        val plain = File(ctx.cacheDir, "plain.m4a").apply { writeBytes(ftyp + box("moov", box("mvhd", ByteArray(96))) + box("mdat", ByteArray(256))) }
        val json = c.manifest(0L).toString().toByteArray(Charsets.UTF_8)
        val gz = ByteArrayOutputStream().also { b -> GZIPOutputStream(b).use { it.write(json) } }.toByteArray()
        assertTrue(Mp4Tags.write(plain, e.sessionFile, Base64.encodeToString(gz, Base64.NO_WRAP), "Weekly", "sum", null, null))
        return e
    }

    /** Opening a meeting, running its effects in order as the ViewModel does; returns the state and the saves. */
    private fun open(
        state: SessionState, env: SessionEnv, agent: studio.primeminutes.ui.AgentUiState, e: SessionLibrary.Entry,
    ): Pair<SessionState, List<Pair<String, String?>>> = runBlocking {
        val o = OpenedSession(Uri.fromFile(e.sessionFile), PrimeMinutesSession.peek(e.sessionFile)!!, null, null, null)
        val next = SessionReducer.sessionOpened(state, env, o)
        val saves = mutableListOf<Pair<String, String?>>()
        next.effects.forEach {
            when (it) {
                is SessionEffect.AgentReset -> agent.reset()
                is SessionEffect.AgentRestore -> agent.restore(it.journal)
                is SessionEffect.Persist -> saves += it.entryId to (it.notes ?: agent.journalText())
                else -> {}
            }
        }
        next.state to saves
    }

    private fun meeting(n: String?) = entry(SessionLibrary.Content(
        listOf(TranscriptEvent.Utterance(0, "hello", 0.0, 1.5, 0)), emptyMap(),
        "sum", null, "Weekly", n, "asr", "backend", "llm",
    ))

    /** What the ViewModel would write for an edit of the open meeting. */
    private fun editedNotes(state: SessionState, env: SessionEnv, agent: studio.primeminutes.ui.AgentUiState): String? {
        val p = SessionReducer.persistEdits(SessionReducer.saveLineText(state, 0, "hello there"), env)
            .effects.filterIsInstance<SessionEffect.Persist>().single()
        return p.notes ?: agent.journalText()
    }

    @Test fun anotherMeetingNeverGetsTheJournalOfThePreviousOne() {
        val journal = "{\"v4\":\"journal\"}"
        val a = meeting(journal)
        val b = meeting(null)
        val c = meeting(notes)
        val env = SessionEnv(strings, SessionLibrary.root(ctx))
        val agent = studio.primeminutes.ui.AgentUiState()
        val s0 = SessionReducer.initial(TranscriptionConfig(), strings)

        val (onA, _) = open(s0, env, agent, a)
        val (onB, _) = open(onA, env, agent, b)
        assertEquals(null, editedNotes(onB, env, agent))
        val (onC, _) = open(onA, env, agent, c)
        assertEquals(null, agent.journalText())
        assertEquals(notes, editedNotes(onC, env, agent))
    }

    /** An edit of A not yet saved when B opens is saved then, with A's journal. */
    @Test fun anUnsavedEditKeepsItsJournalWhenAnotherMeetingOpens() {
        val journal = "{\"v4\":\"journal\"}"
        val a = meeting(journal)
        val b = meeting(null)
        val env = SessionEnv(strings, SessionLibrary.root(ctx))
        val agent = studio.primeminutes.ui.AgentUiState()
        val (onA, _) = open(SessionReducer.initial(TranscriptionConfig(), strings), env, agent, a)
        val (onB, saves) = open(SessionReducer.saveLineText(onA, 0, "hello there"), env, agent, b)
        assertEquals(listOf(a.id to journal), saves)
        assertEquals(b.id, onB.libraryDir?.name)
    }

    @Test fun reloadEditSaveReopen() = runBlocking {
        val e = entry(SessionLibrary.Content(
            listOf(TranscriptEvent.Utterance(0, "hello", 0.0, 1.5, 0)), emptyMap(),
            "sum", "- Ann: send it", "Weekly", notes, "asr-used", "backend-used", "llm-used",
        ))
        val env = SessionEnv(strings, SessionLibrary.root(ctx))
        val waiting = SessionReducer.initial(TranscriptionConfig(), strings).copy(screen = Screen.Session, libraryDir = e.dir)
        val loaded = PrimeMinutesSession.peek(e.sessionFile)!!
        val shown = SessionReducer.transcriptReloaded(
            waiting, env, waiting.sessionGen, OpenedSession(Uri.fromFile(e.sessionFile), loaded, null, null, null),
        ).state

        val edited = SessionReducer.saveLineText(shown, 0, "hello there")
        val p = SessionReducer.persistEdits(edited, env).effects.filterIsInstance<SessionEffect.Persist>().single()
        assertTrue(SessionLibrary.saveEdits(ctx, p.entryId, SessionLibrary.Content(
            p.utterances, p.speakerNames, p.summary, p.actionItems, p.title, p.notes, p.asrModelId, p.asrBackend, p.llmModelId,
        )))

        val again = PrimeMinutesSession.peek(e.sessionFile)!!
        assertEquals("hello there", again.utterances.single().text)
        assertEquals("sum", again.summary)
        assertEquals("- Ann: send it", again.actionItems)
        assertEquals(notes, again.notes)
        assertEquals("asr-used", again.asrModelId)
        assertEquals("backend-used", again.asrBackend)
        assertEquals("llm-used", again.llmModelId)
    }

    /** An old meeting's notes are an AI notes journal: not notes the screen can render, kept all the same. */
    @Test fun reloadEditSaveKeepsAnOldNotesJournal() = runBlocking {
        val journal = "{\"v4\":\"journal\"}"
        val e = entry(SessionLibrary.Content(
            listOf(TranscriptEvent.Utterance(0, "hello", 0.0, 1.5, 0)), emptyMap(),
            "sum", null, "Weekly", journal, "asr", "backend", "llm",
        ))
        val env = SessionEnv(strings, SessionLibrary.root(ctx))
        val waiting = SessionReducer.initial(TranscriptionConfig(), strings).copy(screen = Screen.Session, libraryDir = e.dir)
        val reload = SessionReducer.transcriptReloaded(
            waiting, env, waiting.sessionGen,
            OpenedSession(Uri.fromFile(e.sessionFile), PrimeMinutesSession.peek(e.sessionFile)!!, null, null, null),
        )
        // What the ViewModel does with the two effects.
        val agent = studio.primeminutes.ui.AgentUiState()
        reload.effects.filterIsInstance<SessionEffect.AgentRestore>().forEach { agent.restore(it.journal) }
        val edited = SessionReducer.saveLineText(reload.state, 0, "hello there")
        val p = SessionReducer.persistEdits(edited, env).effects.filterIsInstance<SessionEffect.Persist>().single()
        assertEquals(journal, p.notes ?: agent.journalText())
    }
}
