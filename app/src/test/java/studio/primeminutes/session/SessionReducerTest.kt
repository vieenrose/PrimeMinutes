package studio.primeminutes.session

import android.net.Uri
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import studio.primeminutes.R
import studio.primeminutes.core.config.TranscriptionConfig
import studio.primeminutes.core.events.TranscriptEvent
import studio.primeminutes.data.SpeakerName
import studio.primeminutes.service.TranscriptionService

/** The session screen's transitions, without a screen: state in, state + effects out. */
@RunWith(RobolectricTestRunner::class)   // android.net.Uri
class SessionReducerTest {
    /** Strings come back as "<id>" so assertions don't depend on a locale. */
    private val strings = object : SessionStrings {
        override fun str(id: Int, vararg args: Any) = "#$id"
        override fun plural(id: Int, n: Int, vararg args: Any) = "#$id:$n"
    }
    private val root = File("/data/lib")
    private val env = SessionEnv(strings, root)
    private val s0 = SessionReducer.initial(TranscriptionConfig(), strings)

    private fun utt(i: Int, text: String = "line $i", speaker: Int? = 0) =
        TranscriptEvent.Utterance(i, text, i * 2.0, i * 2.0 + 1.5, speaker)
    private fun entryUri(id: String, name: String = "recording.wav") = Uri.fromFile(File(File(root, id), name))

    private inline fun <reified T> List<SessionEffect>.one(): T = filterIsInstance<T>().single()

    @Test fun launchAudioStartsAFreshTaggedRun() {
        val edited = s0.copy(utterances = listOf(utt(0)), title = "old", summary = "s", sessionGen = 4, statusIsError = true)
        val n = SessionReducer.launchAudio(edited, env, Uri.parse("content://x/a.mp3"), sourceTitle = " Episode 1 ")
        with(n.state) {
            assertEquals(5, sessionGen)
            assertTrue(running); assertFalse(statusIsError)
            assertEquals(Screen.Session, screen)
            assertTrue(utterances.isEmpty()); assertNull(summary)
            assertEquals("Episode 1", title); assertTrue(titleEdited)
            assertNull(libraryDir); assertFalse(recordingRun)
        }
        assertEquals(5, n.effects.one<SessionEffect.StartImport>().gen)
        // The config is applied before the service is asked, and the player pauses.
        val kinds = n.effects.map { it::class }
        assertTrue(kinds.indexOf(SessionEffect.ApplyConfig::class) < kinds.indexOf(SessionEffect.StartImport::class))
        assertTrue(SessionEffect.PausePlayer in n.effects)
    }

    @Test fun anUntitledMeetingIsRenamedFromTheNameItIsListedUnder() {
        assertEquals("Recording 24 Dec", SessionReducer.titleToEdit(s0.copy(title = null), "Recording 24 Dec"))
        assertEquals("Recording 24 Dec", SessionReducer.titleToEdit(s0.copy(title = " "), "Recording 24 Dec"))
        assertEquals("Budget", SessionReducer.titleToEdit(s0.copy(title = "Budget"), "Recording 24 Dec"))
        assertNull("no meeting", SessionReducer.titleToEdit(s0.copy(title = null), null))
        assertNull("still running", SessionReducer.titleToEdit(s0.copy(title = "Budget", running = true), "x"))
    }

    /** The run writes the title when it ends: an editor opened during it would be closed or overwritten. */
    @Test fun theTitleEditorDoesNotOpenDuringARun() {
        val running = s0.copy(title = "Budget", running = true)
        assertFalse(SessionReducer.editTitle(running, "Budget").editingTitle)
        assertFalse(SessionReducer.editTitle(running.copy(editingTitle = true, titleStart = "x"), null).editingTitle)
    }

    @Test fun aRunThatStartsClosesTheTitleEditorAndABlankNameChangesNothing() {
        val editing = SessionReducer.editTitle(s0.copy(title = null), "Recording 24 Dec")
        assertTrue(editing.editingTitle); assertEquals("Recording 24 Dec", editing.titleStart)
        val run = SessionReducer.launchAudio(editing, env, entryUri("20261014-175615")).state
        assertFalse(run.editingTitle); assertNull(run.titleStart)
        val blank = SessionReducer.saveTitle(editing, "  ")
        assertFalse(blank.editingTitle)
        assertNull(blank.title); assertFalse(blank.titleEdited); assertFalse(blank.sessionDirty)
        val saved = SessionReducer.saveTitle(editing, "Budget")
        assertEquals("Budget", saved.title); assertFalse(saved.editingTitle); assertNull(saved.titleStart)
    }

    @Test fun launchingALibraryCaptureBindsItsEntry() {
        val n = SessionReducer.launchAudio(s0, env, entryUri("20261014-175615"))
        assertEquals(File(root, "20261014-175615"), n.state.libraryDir)
        assertTrue(n.state.recordingRun)
    }

    @Test fun aDownloadedItemRunsAsAnImportOfItsOwnEntry() {
        val n = SessionReducer.launchAudio(s0, env, entryUri("20261017-090000", "import_source"), "Episode 7")
        assertEquals(File(root, "20261017-090000"), n.state.libraryDir)
        assertFalse("an import: no ⏭ Next talk, the queue does not supersede it", n.state.recordingRun)
        assertEquals("Episode 7", n.state.title)
    }

    @Test fun aDownloadItemOpensItsScreenAndProcessingReplacesIt() {
        val e = studio.primeminutes.core.library.SessionLibrary.Entry(
            "20261017-090000", File(root, "20261017-090000"), "Episode 7", 0L, 0,
            studio.primeminutes.core.library.SessionLibrary.Status.RECORDED,
            download = studio.primeminutes.core.library.SessionLibrary.PendingDownload("podcast", "https://x/e.mp3"),
        )
        val running = s0.copy(sessionGen = 2)
        val open = SessionReducer.openDownload(running, env, e).state
        assertEquals(Screen.Session, open.screen)
        assertEquals("20261017-090000", open.downloadEntryId)
        assertEquals("Episode 7", open.title)
        assertFalse(open.running)
        assertNull(open.audioUri)
        assertEquals(3, open.sessionGen)
        // The download lands and processing starts: the live view replaces the download card.
        val live = SessionReducer.launchAudio(open, env, entryUri(e.id, "import_source"), e.title).state
        assertNull(live.downloadEntryId)
        assertTrue(live.running)
        assertNull(SessionReducer.leaveToStudio(open, env).state.downloadEntryId)
    }

    @Test fun eventsOfASupersededRunAreDropped() {
        val s = SessionReducer.launchAudio(s0, env, Uri.parse("content://x/a.mp3")).state
        val stale = SessionReducer.onEvent(s, env, s.sessionGen - 1, TranscriptEvent.Status("old"), null)
        assertEquals(s, stale.state)
        val live = SessionReducer.onEvent(s, env, s.sessionGen, TranscriptEvent.Status("now"), null)
        assertEquals("now", live.state.status)
        val untagged = SessionReducer.onEvent(s, env, TranscriptionService.UNTAGGED, TranscriptEvent.Status("export"), null)
        assertEquals("export", untagged.state.status)
    }

    @Test fun completeKeepsInFlightEditsByStartTime() {
        var s = SessionReducer.launchAudio(s0, env, Uri.parse("content://x/a.mp3")).state
        val g = s.sessionGen
        s = SessionReducer.onEvent(s, env, g, TranscriptEvent.UtteranceSnapshot(listOf(utt(0), utt(1)), stable = 1), null).state
        assertEquals(1, s.liveStable)
        s = SessionReducer.saveLineText(s, 1, "fixed")
        // Diarization re-indexed the lines: the edit follows the start time, not the index.
        val final = listOf(utt(5).copy(startSec = 0.0), utt(6).copy(startSec = 2.0, text = "asr"))
        s = SessionReducer.onEvent(s, env, g, TranscriptEvent.Complete(final, speakerCount = 2), null).state
        assertEquals(listOf("line 0", "fixed"), s.utterances.map { it.text })   // the shown text wins at each start time
        assertEquals(listOf(5, 6), s.utterances.map { it.index })
        assertTrue(s.transcriptReady); assertTrue(s.running)   // the summary phase follows
        s = SessionReducer.onEvent(s, env, g, TranscriptEvent.SummaryComplete("sum"), null).state
        assertEquals("sum", s.summary); assertFalse(s.running)
    }

    @Test fun emptyTranscriptEndsTheRun() {
        val s = SessionReducer.launchAudio(s0, env, Uri.parse("content://x/a.mp3")).state
        val n = SessionReducer.onEvent(s, env, s.sessionGen, TranscriptEvent.Complete(emptyList()), null)
        assertFalse(n.state.running)
        assertEquals("#${R.string.status_no_speech}", n.state.status)
    }

    @Test fun anUntranscribedRecordingWaitsForTheModelsInsteadOfReportingNoSpeech() {
        var s = SessionReducer.beginRecording(s0, env).state
        s = SessionReducer.stop(s, env).state
        val g = s.sessionGen
        s = SessionReducer.onEvent(s, env, g, TranscriptEvent.RecordingSaved(entryUri("e1").toString()), null).state
        s = SessionReducer.onEvent(s, env, g, TranscriptEvent.Complete(emptyList(), transcribed = false), null).state
        assertFalse(s.running)
        assertEquals("#${R.string.waiting_models_hint}", s.status)
    }

    @Test fun aRecordingThatWasNotKeptDoesNotAwaitTheModels() {
        var s = SessionReducer.beginRecording(s0, env).state
        s = SessionReducer.stop(s, env).state
        val done = TranscriptEvent.Complete(emptyList(), transcribed = false, awaitingModels = false)
        assertEquals("#${R.string.svc_no_audio_recorded}", SessionReducer.onEvent(s, env, s.sessionGen, done, null).state.status)
        // A microphone error's message stays.
        val failed = SessionReducer.onEvent(s, env, s.sessionGen, TranscriptEvent.Failed("mic"), null).state
        assertEquals(failed.status, SessionReducer.onEvent(failed, env, s.sessionGen, done, null).state.status)
    }

    @Test fun aMeetingTranscribedBehindTheOpenScreenIsReloaded() {
        var s = SessionReducer.beginRecording(s0, env).state
        s = SessionReducer.stop(s, env).state
        val g = s.sessionGen
        s = SessionReducer.onEvent(s, env, g, TranscriptEvent.RecordingSaved(entryUri("e1").toString()), null).state
        s = SessionReducer.onEvent(s, env, g, TranscriptEvent.Complete(emptyList(), transcribed = false), null).state
        val saved = TranscriptEvent.LibrarySaved(entryUri("e1", "session.m4a").toString(), "T")
        val n = SessionReducer.onEvent(s, env, TranscriptionService.UNTAGGED, saved, null)
        assertEquals(g, n.effects.one<SessionEffect.ReloadTranscript>().gen)
        val loaded = SessionReducer.transcriptReloaded(n.state, env, g, opened(listOf(utt(0)))).state
        assertEquals(1, loaded.utterances.size)
        assertEquals("sum", loaded.summary)
        assertFalse(loaded.sessionDirty)
        // Lines already on screen are never overwritten, nor is another session.
        val edited = n.state.copy(utterances = listOf(utt(0, "edited")))
        assertEquals(edited, SessionReducer.transcriptReloaded(edited, env, g, opened(listOf(utt(0)))).state)
        assertEquals(n.state, SessionReducer.transcriptReloaded(n.state, env, g - 1, opened(listOf(utt(0)))).state)
        assertTrue(SessionReducer.onEvent(edited, env, TranscriptionService.UNTAGGED, saved, null)
            .effects.none { it is SessionEffect.ReloadTranscript })
    }

    private fun opened(lines: List<TranscriptEvent.Utterance>, title: String? = "T") = OpenedSession(
        entryUri("e1", "session.m4a"),
        studio.primeminutes.core.session.PrimeMinutesSession.Loaded(
            File("/data/lib/e1/session.m4a"), lines, emptyMap(), "sum", title, null, null, null, null, recovered = true,
        ),
        metaTitle = null, saveUri = null, cover = null,
    )

    /** A recording stopped without speech models, then transcribed by the queue: the screen as it waits. */
    private fun waiting(): SessionState {
        var s = SessionReducer.beginRecording(s0, env).state
        s = SessionReducer.stop(s, env).state
        val g = s.sessionGen
        s = SessionReducer.onEvent(s, env, g, TranscriptEvent.RecordingSaved(entryUri("e1").toString()), null).state
        return SessionReducer.onEvent(s, env, g, TranscriptEvent.Complete(emptyList(), transcribed = false), null).state
    }

    @Test fun aSilentRecordingThatWaitedForTheModelsStopsWaiting() {
        val s = waiting()
        val saved = TranscriptEvent.LibrarySaved(entryUri("e1", "session.m4a").toString(), "T")
        assertTrue(SessionReducer.onEvent(s, env, TranscriptionService.UNTAGGED, saved, null)
            .effects.any { it is SessionEffect.ReloadTranscript })
        val n = SessionReducer.transcriptReloaded(s, env, s.sessionGen, opened(emptyList())).state
        assertEquals("#${R.string.status_no_speech}", n.status)
        assertTrue(n.transcriptReady)
    }

    @Test fun aRenameWhileWaitingKeepsTheTitleAndStillShowsTheTranscript() {
        val renamed = SessionReducer.saveTitle(waiting(), "My talk")
        val saved = TranscriptEvent.LibrarySaved(entryUri("e1", "session.m4a").toString(), "T")
        assertTrue(SessionReducer.onEvent(renamed, env, TranscriptionService.UNTAGGED, saved, null)
            .effects.any { it is SessionEffect.ReloadTranscript })
        val reloaded = SessionReducer.transcriptReloaded(renamed, env, renamed.sessionGen, opened(listOf(utt(0)), "LLM title"))
        assertEquals(1, reloaded.state.utterances.size)
        assertEquals("My talk", reloaded.state.title)
        // Saved at once: the lines it needs to be written with are here now.
        assertEquals("My talk", reloaded.effects.one<SessionEffect.Persist>().title)
        assertFalse(reloaded.state.sessionDirty)
    }

    @Test fun aTranscribedRecordingWithNothingHeardReportsNoSpeech() {
        var s = SessionReducer.beginRecording(s0, env).state
        s = SessionReducer.stop(s, env).state
        val g = s.sessionGen
        s = SessionReducer.onEvent(s, env, g, TranscriptEvent.RecordingSaved(entryUri("e1").toString()), null).state
        s = SessionReducer.onEvent(s, env, g, TranscriptEvent.Complete(emptyList()), null).state
        assertFalse(s.running)
        assertEquals("#${R.string.status_no_speech}", s.status)
    }

    @Test fun titleFillsButNeverOverwrites() {
        var s = SessionReducer.launchAudio(s0, env, Uri.parse("content://x/a.mp3"), "Podcast").state
        s = SessionReducer.onEvent(s, env, s.sessionGen, TranscriptEvent.Title("LLM guess"), null).state
        assertEquals("Podcast", s.title)
        s = SessionReducer.launchAudio(s, env, Uri.parse("content://x/b.mp3")).state
        s = SessionReducer.onEvent(s, env, s.sessionGen, TranscriptEvent.Title("LLM guess"), null).state
        assertEquals("LLM guess", s.title)
    }

    @Test fun failureOffersRetryOnlyInTheSession() {
        val s = SessionReducer.launchAudio(s0, env, Uri.parse("content://x/a.mp3")).state
        val n = SessionReducer.onEvent(s, env, s.sessionGen, TranscriptEvent.Failed("boom"), null)
        assertTrue(n.state.statusIsError); assertFalse(n.state.running)
        assertEquals(s.audioUri, n.effects.one<SessionEffect.OfferRetry>().source)
        // From Studio: a toast, no retry.
        val away = SessionReducer.onEvent(s.copy(screen = Screen.Studio), env, s.sessionGen, TranscriptEvent.Failed("boom"), null)
        assertTrue(away.effects.none { it is SessionEffect.OfferRetry })
        away.effects.one<SessionEffect.Toast>()
    }

    @Test fun recordingFailureLeavesTheBooth() {
        val s = SessionReducer.beginRecording(s0, env).state
        assertEquals(Screen.Capture, s.screen); assertTrue(s.isRecording)
        val n = SessionReducer.onEvent(s, env, s.sessionGen, TranscriptEvent.Failed("mic"), null)
        assertEquals(Screen.Studio, n.state.screen); assertFalse(n.state.isRecording)
    }

    @Test fun beginRecordingIsIdempotentWhileLive() {
        val s = SessionReducer.beginRecording(s0, env).state
        val again = SessionReducer.beginRecording(s, env)
        assertEquals(s, again.state); assertTrue(again.effects.isEmpty())
    }

    @Test fun stopAndSaveLeavesTheQueueingToTheService() {
        var s = SessionReducer.beginRecording(s0, env).state
        val stop = SessionReducer.stop(s, env)
        assertTrue(SessionEffect.StopRecording in stop.effects)
        s = stop.state
        assertEquals(Screen.Session, s.screen); assertTrue(s.pendingAutoProcess); assertTrue(s.running)
        val saved = SessionReducer.onEvent(s, env, s.sessionGen, TranscriptEvent.RecordingSaved(entryUri("e1").toString()), null)
        assertEquals(File(root, "e1"), saved.state.libraryDir)
        assertFalse(saved.state.pendingAutoProcess)
        assertTrue(saved.effects.none { it is SessionEffect.StartRecording })
    }

    @Test fun nextTalkRollsIntoANewRecordingOnlyFromTheBooth() {
        var s = SessionReducer.beginRecording(s0, env).state
        val n = SessionReducer.nextTalk(s, env)
        assertTrue(SessionEffect.StopRecordingDefer in n.effects)
        s = n.state
        val g = s.sessionGen
        val saved = SessionReducer.onEvent(s, env, g, TranscriptEvent.RecordingSaved(entryUri("e1").toString()), null)
        assertEquals(g + 1, saved.effects.one<SessionEffect.StartRecording>().gen)
        assertTrue(saved.state.isRecording); assertEquals(Screen.Capture, saved.state.screen)
        // Left the booth meanwhile: no new recording starts (the service queued the capture).
        val away = SessionReducer.onEvent(s.copy(screen = Screen.Studio), env, g, TranscriptEvent.RecordingSaved(entryUri("e1").toString()), null)
        assertTrue(away.effects.none { it is SessionEffect.StartRecording })
    }

    @Test fun aLibraryResummaryCarriesTheSessionForTheServiceToSave() {
        val names = mapOf(0 to SpeakerName("Ann", confidence = "user"))
        val s = s0.copy(
            utterances = listOf(utt(0)), speakerNames = names, summary = "old", title = "T", actionItems = "- a",
            transcriptReady = true, libraryDir = File(root, "e7"), audioUri = entryUri("e7", "session.m4a"),
        )
        val save = SessionReducer.reSummarize(s, env, journal = "j").effects.one<SessionEffect.StartSummarize>().save!!
        assertEquals("e7", save.entryId)
        assertEquals(listOf(utt(0)), save.utterances); assertEquals(names, save.speakerNames)
        assertEquals("T", save.title)   // kept, or the fallback when a new one is not written
        assertEquals(entryUri("e7", "session.m4a"), save.audioUri)
        // Not a library session, or a watched queue item: nothing to save into.
        assertNull(SessionReducer.reSummarize(s.copy(libraryDir = null), env, null).effects.one<SessionEffect.StartSummarize>().save)
        assertTrue(SessionReducer.reSummarize(s.copy(watchingQueue = true), env, null).effects.none { it is SessionEffect.StartSummarize && it.save != null })
    }

    @Test fun aRunStoppedOutsideTheScreenSettlesIt() {
        // An import the notification's Stop cancelled: no terminal event, the run just ends.
        val running = SessionReducer.launchAudio(s0, env, Uri.parse("content://x/a.mp3")).state
        val n = SessionReducer.runEnded(running, env)
        assertFalse(n.state.running); assertEquals("#${R.string.status_stopped}", n.state.status)
        assertTrue(n.effects.none { it is SessionEffect.StopRun })   // the service already stopped it
        // A recording cancelled from the notification: the booth is left.
        val rec = SessionReducer.runEnded(SessionReducer.beginRecording(s0, env).state, env).state
        assertFalse(rec.isRecording); assertFalse(rec.running); assertEquals(Screen.Studio, rec.screen)
        // A re-summarize stopped mid-way gets its old summary back.
        val r = SessionReducer.reSummarize(s0.copy(utterances = listOf(utt(0)), summary = "old", transcriptReady = true), env, "j").state
        assertEquals("old", SessionReducer.runEnded(r, env).state.summary)
        // A failed reading keeps the reason on the status line.
        val failed = running.copy(status = "#${R.string.svc_summary_failed} [oom]")
        assertEquals(failed.status, SessionReducer.runEnded(failed, env).state.status)
        // Idle or a watched queue item: untouched.
        assertEquals(s0, SessionReducer.runEnded(s0, env).state)
        val watching = running.copy(watchingQueue = true)
        assertEquals(watching, SessionReducer.runEnded(watching, env).state)
    }

    @Test fun stoppedResummaryPutsTheOldSummaryBack() {
        val s = s0.copy(utterances = listOf(utt(0)), summary = "old", title = "T", titleEdited = true, transcriptReady = true)
        val r = SessionReducer.reSummarize(s, env, journal = "j")
        assertNull(r.state.summary); assertTrue(r.state.running)
        assertEquals("T", r.state.title)   // a hand title stays
        assertFalse(r.effects.one<SessionEffect.StartSummarize>().withTitle)
        val stopped = SessionReducer.stop(r.state, env)
        assertEquals("old", stopped.state.summary); assertFalse(stopped.state.running)
        assertEquals("j", stopped.effects.one<SessionEffect.AgentRestore>().journal)
        assertTrue(SessionEffect.StopRun in stopped.effects)
    }

    @Test fun finishedResummaryOffersUndo() {
        var s = s0.copy(utterances = listOf(utt(0)), summary = "old", screen = Screen.Session)
        s = SessionReducer.reSummarize(s, env, journal = null).state
        val done = SessionReducer.onEvent(s, env, s.sessionGen, TranscriptEvent.SummaryComplete("new"), null)
        val undo = done.effects.one<SessionEffect.OfferResummaryUndo>()
        assertEquals("new", done.state.summary)
        assertEquals("old", SessionReducer.undoResummary(done.state, env, undo.undo, undo.gen).state.summary)
        // Not after the session moved on.
        val moved = done.state.copy(sessionGen = done.state.sessionGen + 1)
        assertEquals("new", SessionReducer.undoResummary(moved, env, undo.undo, undo.gen).state.summary)
    }

    @Test fun reSummarizeWritesAFirstSummaryWhenThereIsNone() {
        // The ⋮ Re-summarize on a meeting whose first summary failed or was stopped.
        val s = s0.copy(utterances = listOf(utt(0)), summary = null, transcriptReady = true, screen = Screen.Session)
        assertTrue(SessionReducer.regenerateStaleChildren(s, env, null).effects.none { it is SessionEffect.StartSummarize })
        val r = SessionReducer.reSummarize(s, env, journal = null)
        assertTrue(r.state.running); r.effects.one<SessionEffect.StartSummarize>()
        // Nothing to give back: no Undo offered once it is written.
        val done = SessionReducer.onEvent(r.state, env, r.state.sessionGen, TranscriptEvent.SummaryComplete("first"), null)
        assertEquals("first", done.state.summary); assertTrue(done.effects.none { it is SessionEffect.OfferResummaryUndo })
    }

    @Test fun handEditsMarkTheSessionAndItsChildren() {
        var s = s0.copy(utterances = listOf(utt(0), utt(1)), summary = "sum")
        s = SessionReducer.beginLineEdit(s, 1)
        assertEquals(1, s.editingIndex)
        s = SessionReducer.saveLineText(s, 1, "edited")
        assertEquals("edited", s.utterances[1].text)
        assertTrue(s.sessionDirty); assertTrue(s.transcriptDirty); assertEquals(-1, s.editingIndex); assertEquals(1, s.editSeq)
        // An empty edit is ignored.
        assertEquals(s, SessionReducer.saveLineText(s, 0, ""))
        s = SessionReducer.commitSpeakerName(s, 0, "Alice")
        assertEquals(SpeakerName("Alice", confidence = "user"), s.speakerNames[0])
        s = SessionReducer.commitSpeakerName(s, 0, " ")
        assertNull(s.speakerNames[0])
    }

    @Test fun speakerMergeIsUndoableUntilTheTranscriptChanges() {
        val s = s0.copy(utterances = listOf(utt(0, speaker = 0), utt(1, speaker = 1)))
        val n = SessionReducer.mergeSpeaker(s, env, 1, 0)
        assertEquals(listOf(0, 0), n.state.utterances.map { it.speaker })
        val u = n.effects.one<SessionEffect.OfferSpeakerUndo>()
        assertEquals(listOf(0, 1), SessionReducer.undoSpeakerEdit(n.state, u.gen, u.before, u.after).utterances.map { it.speaker })
        val edited = SessionReducer.saveLineText(n.state, 0, "x")
        assertEquals(edited, SessionReducer.undoSpeakerEdit(edited, u.gen, u.before, u.after))
    }

    @Test fun aKeptSpeakerEditOffersReSummarizeForSummaryOrActionItems() {
        val s = s0.copy(utterances = listOf(utt(0, speaker = 0), utt(1, speaker = 1)), actionItems = "- do it")
        val n = SessionReducer.mergeSpeaker(s, env, 1, 0)
        val u = n.effects.one<SessionEffect.OfferSpeakerUndo>()
        assertFalse(u.nameOnly)
        assertTrue(SessionReducer.speakerEditKept(n.state, u.gen, u.after).transcriptDirty)   // action items alone
        assertTrue(SessionReducer.speakerEditKept(n.state.copy(actionItems = null, summary = "sum"), u.gen, u.after).transcriptDirty)
        // nothing to regenerate, a run in flight, another session or a later rewrite: no question
        assertFalse(SessionReducer.speakerEditKept(n.state.copy(actionItems = null), u.gen, u.after).transcriptDirty)
        assertFalse(SessionReducer.speakerEditKept(n.state.copy(running = true), u.gen, u.after).transcriptDirty)
        assertFalse(SessionReducer.speakerEditKept(n.state, u.gen + 1, u.after).transcriptDirty)
        val undone = SessionReducer.undoSpeakerEdit(n.state, u.gen, u.before, u.after)
        assertFalse(SessionReducer.speakerEditKept(undone, u.gen, u.after).transcriptDirty)
        // a line edit with only action items marks them stale too
        assertTrue(SessionReducer.saveLineText(s, 0, "x").transcriptDirty)
    }

    @Test fun transcriptEditsUndoAndRedoFromTheTopBar() {
        var s = s0.copy(utterances = listOf(utt(0, "We agreed. Yeah but", 0), utt(1, "what about it?", 1)))
        val original = s.utterances
        assertFalse(SessionReducer.canUndoEdit(s))
        // boundary move, then a text edit, then a split: three steps
        s = SessionReducer.moveBoundary(s, env, 1, 2).state
        assertEquals("We agreed.", s.utterances[0].text)
        s = SessionReducer.saveLineText(s, 0, "We all agreed.")
        s = SessionReducer.splitLine(s, env, 1, 2, 2).state
        assertEquals(3, s.utterances.size)
        assertEquals(3, s.editUndo.size)
        s = SessionReducer.undoEdit(s)                      // split undone
        assertEquals(2, s.utterances.size); assertTrue(SessionReducer.canRedoEdit(s))
        s = SessionReducer.undoEdit(s)                      // text undone
        assertEquals("We agreed.", s.utterances[0].text)
        s = SessionReducer.redoEdit(s)                      // text redone
        assertEquals("We all agreed.", s.utterances[0].text)
        s = SessionReducer.undoEdit(SessionReducer.undoEdit(s))
        assertEquals(original, s.utterances); assertFalse(SessionReducer.canUndoEdit(s)); assertTrue(s.sessionDirty)
        // a new edit drops the redo branch
        s = SessionReducer.reassignLine(s, env, 0, 1).state
        assertFalse(SessionReducer.canRedoEdit(s)); assertTrue(SessionReducer.canUndoEdit(s))
        // the snackbar's Undo is the same step
        val n = SessionReducer.moveBoundary(s, env, 1, 3)
        val u = n.effects.one<SessionEffect.OfferSpeakerUndo>()
        val back = SessionReducer.undoSpeakerEdit(n.state, u.gen, u.before, u.after)
        assertEquals(s.utterances, back.utterances); assertTrue(SessionReducer.canRedoEdit(back))
    }

    @Test fun undoStopsWhenSomethingElseRewroteTheTranscript() {
        var s = s0.copy(utterances = listOf(utt(0, "a b", 0), utt(1, "c d", 1)))
        s = SessionReducer.moveBoundary(s, env, 1, 1).state
        assertTrue(SessionReducer.canUndoEdit(s))
        // a run (or a script conversion) replaces the list: the step no longer applies
        val rewritten = s.copy(utterances = s.utterances.map { it.copy(text = it.text.uppercase()) })
        assertFalse(SessionReducer.canUndoEdit(rewritten))
        assertEquals(rewritten, SessionReducer.undoEdit(rewritten))
        // nor while a run is in flight, and a new session starts with an empty history
        assertFalse(SessionReducer.canUndoEdit(s.copy(running = true)))
        val cleared = SessionReducer.clearSession(s, env).state
        assertTrue(cleared.editUndo.isEmpty() && cleared.editRedo.isEmpty())
    }

    @Test fun anEditThatChangesNothingIsNotAStep() {
        val s = s0.copy(utterances = listOf(utt(0, "same", 0)))
        assertTrue(SessionReducer.saveLineText(s, 0, "same").editUndo.isEmpty())
        assertTrue(SessionReducer.reassignLine(s, env, 0, 0).state.editUndo.isEmpty())
    }

    @Test fun boundaryMovesAndSplitsAreSavedAtOnce() {
        val s = s0.copy(utterances = listOf(utt(0, "We agreed. Yeah but", 0), utt(1, "what about it?", 1)), libraryDir = File(root, "e1"))
        val moved = SessionReducer.moveBoundary(s, env, 1, 2)
        assertEquals("e1", moved.effects.one<SessionEffect.Persist>().entryId)
        assertEquals("We agreed.", moved.effects.one<SessionEffect.Persist>().utterances[0].text)
        assertFalse(moved.state.sessionDirty)
        val split = SessionReducer.splitLine(moved.state, env, 1, 1, 2)
        assertEquals(3, split.effects.one<SessionEffect.Persist>().utterances.size)
    }

    @Test fun persistOnlyWhenDirtyIdleAndLibraryBound() {
        val s = s0.copy(utterances = listOf(utt(0)), libraryDir = File(root, "e1"), sessionDirty = true)
        val n = SessionReducer.persistEdits(s, env)
        assertEquals("e1", n.effects.one<SessionEffect.Persist>().entryId)
        assertFalse(n.state.sessionDirty)
        assertTrue(SessionReducer.persistEdits(s.copy(running = true), env).effects.isEmpty())
        assertTrue(SessionReducer.persistEdits(s.copy(libraryDir = null), env).effects.isEmpty())
        assertTrue(SessionReducer.persistEdits(n.state, env).effects.isEmpty())
    }

    @Test fun leavingAWatchedQueueItemReleasesRunning() {
        val e = studio.primeminutes.core.library.SessionLibrary.Entry(
            id = "q1", dir = File(root, "q1"), createdAt = 0L, title = null,
            status = studio.primeminutes.core.library.SessionLibrary.Status.RECORDED, durationSec = 0,
        )
        var s = s0.copy(queueItemId = "q1", queueUtterances = listOf(utt(0)), queueTitle = "Q", queueLabel = "reading")
        s = SessionReducer.watchQueueItem(s, env, e, null).state
        assertTrue(s.watchingQueue); assertTrue(s.running); assertEquals("Q", s.title); assertEquals(1, s.utterances.size)
        // Queue events stream into the watched view…
        s = SessionReducer.onEvent(s, env, TranscriptionService.QUEUE_GEN, TranscriptEvent.Utterance(1, "b", 2.0, 3.0), "q1").state
        assertEquals(2, s.utterances.size); assertEquals(2, s.queueUtterances.size)
        // …until the drain moves on to the next item: the view keeps what it showed, and is no longer
        // in progress (nothing feeds it; it used to stay running, with Studio's processing banner).
        s = SessionReducer.onEvent(s, env, TranscriptionService.QUEUE_GEN, TranscriptEvent.Status("next"), "q2").state
        assertFalse(s.watchingQueue); assertEquals("q2", s.queueItemId); assertEquals(2, s.utterances.size)
        assertFalse(s.running); assertEquals("reading", s.status)
        val back = SessionReducer.leaveToStudio(s.copy(watchingQueue = true), env).state
        assertFalse(back.running); assertEquals(Screen.Studio, back.screen)
    }

    @Test fun aWatchedQueueItemWhoseQueueEndedSettles() {
        val e = studio.primeminutes.core.library.SessionLibrary.Entry(
            id = "q1", dir = File(root, "q1"), createdAt = 0L, title = null,
            status = studio.primeminutes.core.library.SessionLibrary.Status.RECORDED, durationSec = 0,
        )
        val watching = SessionReducer.watchQueueItem(s0.copy(queueItemId = "q1", queueLabel = "transcribing"), env, e, null).state
        val n = SessionReducer.queueEnded(watching, env).state
        assertFalse(n.running); assertFalse(n.watchingQueue); assertEquals("#${R.string.status_stopped}", n.status)
        // A failed reading keeps its reason; a screen not watching the queue is not touched.
        val failed = watching.copy(status = "#${R.string.svc_summary_failed} [oom]")
        assertEquals(failed.status, SessionReducer.queueEnded(failed, env).state.status)
        val own = SessionReducer.launchAudio(s0, env, Uri.parse("content://x/a.mp3")).state
        assertEquals(own, SessionReducer.queueEnded(own, env).state)
    }

    @Test fun aNoSpeechTitleIsNotASavedTitle() {
        val loaded = studio.primeminutes.core.session.PrimeMinutesSession.Loaded(
            audio = File("/data/lib/e1/session.m4a"), utterances = listOf(utt(0)), speakerNames = emptyMap(),
            summary = null, title = null, notes = null, asrModelId = null, asrBackend = null, llmModelId = null, recovered = true,
        )
        fun open(meta: String?) = SessionReducer.sessionOpened(s0, env, OpenedSession(entryUri("e1", "session.m4a"), loaded, meta, null, null)).state
        assertTrue(open("Budget review").titleEdited)
        // A re-summarize writes a title over it.
        assertFalse(open("No speech detected").titleEdited)
        assertFalse(open("未偵測到語音").titleEdited)
    }

    @Test fun deletingTheOpenSessionStopsItsRun() {
        val s = SessionReducer.launchAudio(s0, env, entryUri("e1")).state
        val e = studio.primeminutes.core.library.SessionLibrary.Entry(
            id = "e1", dir = File(root, "e1"), createdAt = 0L, title = null,
            status = studio.primeminutes.core.library.SessionLibrary.Status.RECORDED, durationSec = 0,
        )
        val n = SessionReducer.deleteEntries(s, env, listOf(e))
        assertTrue(SessionEffect.StopRun in n.effects)
        assertFalse(n.state.running); assertNull(n.state.libraryDir)
        n.effects.one<SessionEffect.DeleteEntries>()
    }

    @Test fun llmChangeMarksTheSummaryStale() {
        val s = s0.copy(summary = "sum", utterances = listOf(utt(0)))
        val n = SessionReducer.configChanged(s, env, s.config.copy(llmModelId = s.config.llmModelId + "-other"))
        assertTrue(n.state.summaryStale)
        n.effects.one<SessionEffect.SaveConfig>()
    }

    @Test fun aReRunCarriesNamesByTimeOverlap() {
        val old = listOf(utt(0, speaker = 0), utt(1, speaker = 1), utt(2, speaker = 0))
        val names = mapOf(0 to SpeakerName("Mark", person = "p1"), 1 to SpeakerName("Lin"))
        val n = SessionReducer.launchAudio(s0.copy(utterances = old, speakerNames = names), env, entryUri("e1"), carry = SpeakerCarry(old, names))
        assertTrue(n.state.speakerNames.isEmpty())
        // The new run numbers the speakers the other way round.
        val fresh = listOf(utt(0, speaker = 1), utt(1, speaker = 0), utt(2, speaker = 1))
        val done = SessionReducer.onEvent(n.state, env, n.state.sessionGen, TranscriptEvent.Complete(fresh, 2), null)
        assertEquals("Mark", done.state.speakerNames[1]?.name); assertEquals("p1", done.state.speakerNames[1]?.person)
        assertEquals("Lin", done.state.speakerNames[0]?.name)
        assertNull(done.state.carry)
        assertTrue(done.state.sessionDirty)
        assertTrue(done.effects.any { it is SessionEffect.Notify })
    }

    @Test fun linkingASpeakerKeepsThePerson() {
        val s = SessionReducer.linkSpeaker(s0.copy(utterances = listOf(utt(0))), 0, "p9", " Mark ")
        assertEquals(SpeakerName("Mark", person = "p9"), s.speakerNames[0]); assertTrue(s.sessionDirty)
        assertTrue(SessionReducer.linkSpeaker(s, 0, null, "").speakerNames.isEmpty())
    }

    @Test fun namingASpeakerIsUndoable() {
        val s = s0.copy(utterances = listOf(utt(0, speaker = 0), utt(1, speaker = 1)))
        val before = s.utterances to s.speakerNames
        val named = SessionReducer.linkSpeaker(s, 0, "p9", "Mark")
        assertTrue(SessionReducer.canUndoEdit(named))
        // the top bar's Undo, then Redo
        val undone = SessionReducer.undoEdit(named)
        assertNull(undone.speakerNames[0]); assertTrue(SessionReducer.canRedoEdit(undone))
        assertEquals("Mark", SessionReducer.redoEdit(undone).speakerNames[0]?.name)
        // the snackbar's Undo is the same step
        assertNull(SessionReducer.undoSpeakerEdit(named, named.sessionGen, before, named.utterances).speakerNames[0])
        // the same name again records nothing
        assertEquals(named.editUndo, SessionReducer.linkSpeaker(named, 0, "p9", "Mark").editUndo)
        // a second naming after it: the first one's snackbar no longer undoes anything
        val twice = SessionReducer.linkSpeaker(named, 1, null, "Lin")
        assertEquals(twice, SessionReducer.undoSpeakerEdit(twice, twice.sessionGen, before, twice.utterances))
        // naming keeps the earlier steps: a merge before it is still undoable after
        val merged = SessionReducer.mergeSpeaker(s, env, 1, 0).state
        val back = SessionReducer.undoEdit(SessionReducer.undoEdit(SessionReducer.linkSpeaker(merged, 0, null, "Mark")))
        assertEquals(listOf(0, 1), back.utterances.map { it.speaker }); assertTrue(back.speakerNames.isEmpty())
    }

    // --- Hand-edits vs re-runs ---

    @Test fun editingTheSummaryOrActionsMarksItAndReSummarizeAsks() {
        val s = s0.copy(utterances = listOf(utt(0)), summary = "ai", actionItems = "- a", transcriptReady = true)
        assertFalse(SessionReducer.needsRerunConfirm(s, RerunAsk.RESUMMARIZE))
        assertFalse(SessionReducer.saveSummary(s, "ai").summaryEdited)   // unchanged text is no edit
        val e = SessionReducer.saveSummary(s, "mine")
        assertTrue(e.summaryEdited)
        assertTrue(SessionReducer.needsRerunConfirm(e, RerunAsk.RESUMMARIZE))
        assertTrue(SessionReducer.needsRerunConfirm(e, RerunAsk.REGENERATE_STALE))
        assertFalse(SessionReducer.needsRerunConfirm(e, RerunAsk.RETRANSCRIBE))
        assertTrue(SessionReducer.saveActions(s, "- b").summaryEdited)
    }

    @Test fun aConfirmedReSummarizeClearsTheMarkAndItsUndoRestoresIt() {
        val e = SessionReducer.saveSummary(s0.copy(utterances = listOf(utt(0)), summary = "ai"), "mine")
        val r = SessionReducer.reSummarize(e, env, journal = null).state
        assertFalse(r.summaryEdited); assertNull(r.summary)
        val u = r.resummaryUndo!!
        assertTrue(u.summaryEdited)
        val back = SessionReducer.undoResummary(r.copy(running = false, summary = "new"), env, u, r.sessionGen).state
        assertEquals("mine", back.summary); assertTrue(back.summaryEdited)
        // A stopped re-summarize puts the edited summary back, mark included.
        val stopped = SessionReducer.stop(r, env).state
        assertEquals("mine", stopped.summary); assertTrue(stopped.summaryEdited)
    }

    @Test fun editingALineMarksItAndReTranscribeAsks() {
        val s = s0.copy(utterances = listOf(utt(0), utt(1)))
        assertFalse(SessionReducer.needsRerunConfirm(s, RerunAsk.RETRANSCRIBE))
        val e = SessionReducer.saveLineText(s, 1, "fixed")
        assertTrue(e.linesEdited)
        assertTrue(SessionReducer.needsRerunConfirm(e, RerunAsk.RETRANSCRIBE))
        assertFalse(SessionReducer.needsRerunConfirm(e, RerunAsk.RESUMMARIZE))
        // A new run starts clean.
        assertFalse(SessionReducer.launchAudio(e, env, entryUri("20261014-175615")).state.linesEdited)
    }

    @Test fun anEditedLineKeepsItsTextAcrossSpeakerMergesAndMoves() {
        val s = s0.copy(utterances = listOf(utt(0, speaker = 0), utt(1, speaker = 1), utt(2, speaker = 1)))
        val e = SessionReducer.saveLineText(s, 1, "my fix")
        val merged = SessionReducer.mergeSpeaker(e, env, from = 1, into = 0).state
        assertEquals("my fix", merged.utterances[1].text); assertEquals(0, merged.utterances[1].speaker)
        assertTrue(merged.linesEdited)
        val moved = SessionReducer.reassignLine(e, env, 1, 0).state
        assertEquals("my fix", moved.utterances[1].text)
    }

    @Test fun openingASessionRestoresItsEditMarks() {
        val loaded = studio.primeminutes.core.session.PrimeMinutesSession.Loaded(File("/s.m4a"), listOf(utt(0)), emptyMap(), "x", "t", null, null, null, null, true)
        val o = OpenedSession(Uri.parse("file:///s.m4a"), loaded, null, null, null, studio.primeminutes.core.library.UserEdits(summary = true, lines = true))
        val n = SessionReducer.sessionOpened(s0, env, o).state
        assertTrue(n.summaryEdited); assertTrue(n.linesEdited)
        val plain = SessionReducer.sessionOpened(n, env, o.copy(edits = studio.primeminutes.core.library.UserEdits())).state
        assertFalse(plain.summaryEdited); assertFalse(plain.linesEdited)
    }

    // --- Find and replace ---

    private fun meeting() = s0.copy(
        libraryDir = File(root, "20261227-100000"), audioUri = entryUri("20261227-100000"), sessionGen = 3,
        utterances = listOf(
            TranscriptEvent.Utterance(0, "佩付款", 0.0, 1.5, 0, tokenTimes = listOf(0.1, 0.5, 0.9)), utt(1, "佩服他用佩", 1), utt(2, "佩", 0)),
        speakerNames = mapOf(0 to SpeakerName("佩佩", confidence = "user")),
        title = "佩專案", summary = "S1 介紹佩 [0:01]", actionItems = "- 測試佩 [0:02]",
    )
    private fun replace(s: SessionState, to: String, keep: (studio.primeminutes.core.text.FindReplace.Match) -> Boolean = { true }): Next {
        val src = SessionReducer.replaceSources(s)
        return SessionReducer.replaceAll(s, env, src, studio.primeminutes.core.text.FindReplace.find(src, "佩").matches.filter(keep), to)
    }

    @Test fun replaceAllCorrectsEveryTextAndNothingElseAndIsSavedAtOnce() {
        val m = meeting()
        val n = replace(m, "Alipay")
        with(n.state) {
            assertEquals(listOf("Alipay付款", "Alipay服他用Alipay", "Alipay"), utterances.map { it.text })
            assertEquals("Alipay專案", title); assertEquals("S1 介紹Alipay [0:01]", summary); assertEquals("- 測試Alipay [0:02]", actionItems)
            assertEquals(m.speakerNames, speakerNames)
            assertEquals("only the text of a line changes", m.utterances, utterances.mapIndexed { i, u -> u.copy(text = m.utterances[i].text) })
            assertTrue(titleEdited); assertTrue(summaryEdited); assertTrue(linesEdited); assertFalse(transcriptDirty)
        }
        val saved = n.effects.one<SessionEffect.Persist>()
        assertEquals("Alipay專案", saved.title); assertEquals("Alipay", saved.utterances[2].text)
        // Kept: the same offer to rebuild the summary as after a line edit.
        val u = n.effects.one<SessionEffect.OfferReplaceUndo>()
        assertTrue(u.lines); assertTrue(SessionReducer.speakerEditKept(n.state, u.gen, u.step.after.utterances).transcriptDirty)
    }

    @Test fun oneUndoRestoresEverythingAndRedoBringsItBack() {
        val m = meeting()
        val n = replace(m, "Alipay"); val u = n.effects.one<SessionEffect.OfferReplaceUndo>()
        val back = SessionReducer.undoReplace(n.state, u.gen, u.step)
        assertEquals(m.utterances, back.utterances); assertEquals(m.title, back.title); assertEquals(m.summary, back.summary); assertEquals(m.actionItems, back.actionItems)
        assertFalse(back.titleEdited); assertFalse(back.summaryEdited); assertFalse(back.linesEdited)
        assertTrue("saved again", back.sessionDirty); assertFalse(SessionReducer.canUndoEdit(back))
        assertEquals("the snackbar acts once", back, SessionReducer.undoReplace(back, u.gen, u.step))
        val redone = SessionReducer.redoEdit(back)
        assertEquals(n.state.utterances, redone.utterances); assertEquals(n.state.summary, redone.summary); assertTrue(redone.summaryEdited)
    }

    @Test fun undoLeavesATextThatWasRewrittenSince() {
        val n = replace(meeting(), "Alipay").state
        val resummarized = SessionReducer.saveSummary(n, "new summary")
        val back = SessionReducer.undoEdit(resummarized)
        assertEquals("new summary", back.summary); assertEquals("佩專案", back.title); assertEquals("佩付款", back.utterances[0].text)
    }

    @Test fun uncheckedMatchesAndTextsLeftBlankStay() {
        val m = meeting()
        // Only the second match of line 1 is ticked, and the title.
        val n = replace(m, "Alipay") { (it.line == 1 && it.start > 0) || it.field == studio.primeminutes.core.text.FindReplace.Field.TITLE }.state
        assertEquals(listOf("佩付款", "佩服他用Alipay", "佩"), n.utterances.map { it.text })
        assertEquals("Alipay專案", n.title); assertEquals(m.summary, n.summary); assertFalse(n.summaryEdited)
        val del = replace(m, "").state
        assertEquals("a line never becomes empty", listOf("付款", "服他用", "佩"), del.utterances.map { it.text })
        assertEquals("專案", del.title)
    }

    @Test fun replaceOnlyInTheTitleUndoesAndDoesNotOfferToRebuildTheSummary() {
        val m = meeting()
        val n = replace(m, "Alipay") { it.field == studio.primeminutes.core.text.FindReplace.Field.TITLE }
        val u = n.effects.one<SessionEffect.OfferReplaceUndo>()
        assertFalse(u.lines); assertFalse(n.state.linesEdited)
        assertEquals("佩專案", SessionReducer.undoReplace(n.state, u.gen, u.step).title)
    }

    @Test fun replaceDoesNothingDuringARunOrOnTextsThatMoved() {
        val m = meeting()
        assertTrue(replace(m.copy(running = true), "x").effects.isEmpty())
        val src = SessionReducer.replaceSources(m)
        val ms = studio.primeminutes.core.text.FindReplace.find(src, "佩").matches
        val moved = m.copy(utterances = m.utterances.map { it.copy(text = "其他內容很長很長") }, title = null, summary = null, actionItems = null)
        assertEquals(moved, SessionReducer.replaceAll(moved, env, src, ms, "x").state)
        val same = replace(m, "佩")
        assertEquals("nothing to change", m, same.state); assertTrue(same.effects.isEmpty())
    }
}
