package cc.tomko.outify.core.spirc

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkRecoveryTest {
    private val recovery = NetworkRecovery()

    @Test
    fun retriesOnceAfterValidatedInternetReturns() {
        assertFalse(recovery.update(true, SpircState.Ready, true))
        assertFalse(recovery.update(false, SpircState.Rebuilding, true))
        assertFalse(recovery.update(false, SpircState.Failed, true))
        assertTrue(recovery.update(true, SpircState.Failed, true))
        assertTrue(recovery.consume())
        assertFalse(recovery.update(true, SpircState.Failed, true))
    }

    @Test
    fun letsNativeRecoveryFinishFirst() {
        recovery.update(false, SpircState.Ready, true)
        assertFalse(recovery.update(true, SpircState.Rebuilding, true))
        assertTrue(recovery.update(true, SpircState.Failed, true))
    }

    @Test
    fun successfulRecoveryDisarmsRetry() {
        recovery.update(false, SpircState.Ready, true)
        recovery.update(true, SpircState.Rebuilding, true)
        assertFalse(recovery.update(true, SpircState.Ready, true))
        assertFalse(recovery.update(true, SpircState.Failed, true))
    }

    @Test
    fun doesNotRetryStartupUnrelatedFailuresLogoutOrDisabledMode() {
        recovery.update(false, SpircState.Starting, true)
        assertFalse(recovery.update(true, SpircState.Failed, true))
        recovery.update(true, SpircState.Ready, true)
        assertFalse(recovery.update(true, SpircState.Failed, true))
        recovery.update(false, SpircState.Ready, true)
        assertFalse(recovery.update(true, SpircState.Failed, false))
        recovery.update(false, SpircState.Ready, true)
        recovery.update(false, SpircState.Stopped, true)
        assertFalse(recovery.update(true, SpircState.Failed, true))
    }
}
