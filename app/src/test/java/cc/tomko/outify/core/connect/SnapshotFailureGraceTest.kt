package cc.tomko.outify.core.connect

import cc.tomko.outify.data.repository.CollectionSession
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapshotFailureGraceTest {
    private fun snapshot(activeDevice: String) = ConnectPlayback(
        target = ConnectTarget(CollectionSession("account", "login"), 1, 1, 1, activeDevice, ""),
        localDeviceId = "local",
        deviceName = "Outify",
        uri = "spotify:track:abc",
        durationMs = 180_000,
        positionMs = 0,
        sampledAtMs = 0,
        speed = 1.0,
        playing = true,
        buffering = false,
        shuffle = false,
        repeatContext = false,
        repeatTrack = false,
    )

    private var now = 0L
    private val grace = SnapshotFailureGrace(windowMs = 5_000L, clock = { now })

    @Test
    fun localSnapshotSurvivesABriefReconnect() {
        assertTrue(grace.keep(snapshot("local")))
        now += 600
        assertTrue(grace.keep(snapshot("local")))
    }

    @Test
    fun localSnapshotIsClearedOnceFailuresOutlastTheWindow() {
        assertTrue(grace.keep(snapshot("local")))
        now += 5_000
        assertFalse(grace.keep(snapshot("local")))
    }

    @Test
    fun remoteOrMissingSnapshotsAreNeverKept() {
        assertFalse(grace.keep(snapshot("speaker")))
        assertFalse(grace.keep(null))
    }

    @Test
    fun aSuccessfulReadStartsANewWindow() {
        assertTrue(grace.keep(snapshot("local")))
        now += 4_000
        grace.reset()
        now += 4_000
        assertTrue(grace.keep(snapshot("local")))
        now += 4_999
        assertTrue(grace.keep(snapshot("local")))
    }
}
