package studio.primeminutes.core.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.primeminutes.core.models.DownloadPlan.Action
import studio.primeminutes.core.models.DownloadPlan.Consent

/** The first-use download prompt: asked before any byte unless the user agreed for this network. */
class DownloadPlanTest {
    private val both = DownloadPlan.pending(false, 270_000_000, false, 2_211_000_000)
    private val none = DownloadPlan.pending(true, 270_000_000, true, 2_211_000_000)

    @Test fun pendingCountsOnlyWhatIsMissing() {
        assertEquals(2_481_000_000, both.total)
        assertEquals(2_211_000_000, DownloadPlan.pending(true, 270_000_000, false, 2_211_000_000).total)
        assertFalse(none.any)
    }

    @Test fun nothingToDownloadNeverAsks() {
        Consent.values().forEach { c -> listOf(true, false).forEach { w -> assertEquals(Action.PROCEED, DownloadPlan.decide(c, w, none)) } }
    }

    @Test fun unsetAlwaysAsks() {
        assertEquals(Action.ASK, DownloadPlan.decide(Consent.UNSET, true, both))
        assertEquals(Action.ASK, DownloadPlan.decide(Consent.UNSET, false, both))
    }

    @Test fun wifiOnlyAsksOnMobileData() {
        assertEquals(Action.PROCEED, DownloadPlan.decide(Consent.WIFI_ONLY, true, both))
        assertEquals(Action.ASK, DownloadPlan.decide(Consent.WIFI_ONLY, false, both))
    }

    @Test fun anyNetworkProceeds() {
        assertEquals(Action.PROCEED, DownloadPlan.decide(Consent.ANY_NETWORK, false, both))
    }

    @Test fun prefetchOnlyWithConsentForThisNetwork() {
        assertFalse(DownloadPlan.mayPrefetch(Consent.UNSET, true, both))
        assertFalse(DownloadPlan.mayPrefetch(Consent.WIFI_ONLY, false, both))
        assertTrue(DownloadPlan.mayPrefetch(Consent.WIFI_ONLY, true, both))
        assertTrue(DownloadPlan.mayPrefetch(Consent.ANY_NETWORK, false, both))
        assertFalse(DownloadPlan.mayPrefetch(Consent.ANY_NETWORK, true, none))
    }

    /** A model migration (E4B mobile-v1 installed, mobile-v2 missing): nothing waits for the new model,
     *  and its GBs are fetched in the background on Wi-Fi only. */
    @Test fun anUpgradeNeverBlocksARunAndWaitsForWifi() {
        val upgrade = DownloadPlan.pending(true, 270_000_000, false, 2_260_000_000, replacedReady = true)
        assertTrue(upgrade.any && upgrade.readerUpgrade)
        assertEquals(0L, upgrade.blocking)
        Consent.values().forEach { c -> listOf(true, false).forEach { w -> assertEquals(Action.PROCEED, DownloadPlan.decide(c, w, upgrade)) } }
        assertTrue(DownloadPlan.mayPrefetch(Consent.ANY_NETWORK, true, upgrade))
        assertTrue(DownloadPlan.mayPrefetch(Consent.WIFI_ONLY, true, upgrade))
        assertFalse(DownloadPlan.mayPrefetch(Consent.ANY_NETWORK, false, upgrade))
        assertFalse(DownloadPlan.mayPrefetch(Consent.UNSET, true, upgrade))
        // Speech still missing: the run needs it, so the normal rules apply.
        val withSpeech = DownloadPlan.pending(false, 270_000_000, false, 2_260_000_000, replacedReady = true)
        assertEquals(270_000_000L, withSpeech.blocking)
        assertTrue(DownloadPlan.mayPrefetch(Consent.ANY_NETWORK, false, withSpeech))
        // No old model: not an upgrade.
        assertFalse(DownloadPlan.pending(true, 0, false, 2_260_000_000).readerUpgrade)
    }

    // A recognizer latency switch (or the move off the pre-variant model): the installed one keeps transcribing.
    @Test fun aSpeechStandInBlocksNothingAndWaitsForWifi() {
        val p = DownloadPlan.pending(false, 155_000_000, true, 0, speechStandIn = true)
        assertTrue(p.speechUpgrade); assertEquals(0L, p.blocking); assertEquals(155_000_000L, p.total)
        assertEquals(Action.PROCEED, DownloadPlan.decide(Consent.UNSET, false, p))
        assertFalse(DownloadPlan.mayPrefetch(Consent.ANY_NETWORK, false, p))
        assertTrue(DownloadPlan.mayPrefetch(Consent.ANY_NETWORK, true, p))
    }

    @Test fun noSpeechInstalledStillBlocks() {
        val p = DownloadPlan.pending(false, 260_000_000, true, 0, speechStandIn = false)
        assertFalse(p.speechUpgrade); assertEquals(260_000_000L, p.blocking)
    }

    @Test fun downloadsNeedConsentForTheCurrentNetwork() {
        assertFalse(DownloadPlan.allows(DownloadPlan.Consent.UNSET, true))
        assertFalse(DownloadPlan.allows(DownloadPlan.Consent.WIFI_ONLY, false))
        assertTrue(DownloadPlan.allows(DownloadPlan.Consent.WIFI_ONLY, true))
        assertTrue(DownloadPlan.allows(DownloadPlan.Consent.ANY_NETWORK, false))
    }
}
