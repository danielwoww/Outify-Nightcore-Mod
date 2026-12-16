package cc.tomko.outify.services

import cc.tomko.outify.core.spirc.SpircState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackResumptionTest {
    @Test
    fun metadataQueriesNeverRestartConnect() {
        for (state in SpircState.entries) {
            assertFalse(shouldRestartForResumption(false, state))
        }
    }

    @Test
    fun playbackRequestsOnlyRestartAnUnavailableRuntime() {
        assertFalse(shouldRestartForResumption(true, SpircState.Ready))
        assertFalse(shouldRestartForResumption(true, SpircState.Starting))
        assertFalse(shouldRestartForResumption(true, SpircState.Rebuilding))
        assertTrue(shouldRestartForResumption(true, SpircState.Failed))
        assertTrue(shouldRestartForResumption(true, SpircState.Stopped))
    }
}
