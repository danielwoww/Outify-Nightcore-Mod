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

    @Test
    fun emptyRosterSharesTheFailedReadDeadline() {
        val local = snapshot("local")
        assertTrue(grace.keepOnRead(local, snapshot(""), true))
        now += 4_999
        assertTrue(grace.keep(local))
        now++
        assertFalse(grace.keepOnRead(local, snapshot(""), true))
    }

    @Test
    fun clearOwnershipChangesTakeEffectImmediately() {
        val local = snapshot("local")
        val empty = snapshot("")
        assertFalse(grace.keepOnRead(local, snapshot("speaker"), true))
        assertFalse(grace.keepOnRead(local, empty, false))
        assertFalse(grace.keepOnRead(local, empty.copy(target = empty.target.copy(runtime = 2)), true))
        assertFalse(grace.keepOnRead(snapshot("speaker"), empty, true))
        assertFalse(grace.keepOnRead(null, empty, true))
    }

    @Test
    fun pendingActivationSurvivesOnlyBrieflyAndYieldsToRemote() {
        val empty = snapshot("")
        assertFalse(grace.keepOnRead(empty, empty, false))
        assertTrue(grace.keepOnRead(empty, empty, true))
        now += 5_000
        assertFalse(grace.keepOnRead(empty, empty, true))
        assertFalse(grace.keepOnRead(empty, snapshot("speaker"), true))
        assertFalse(grace.keepOnRead(empty, empty, false))
    }

    @Test
    fun liveDecoderSurvivesFirstEmptyPollButYieldsToConfirmedRemote() {
        val empty = snapshot("")
        assertFalse(grace.keepOnRead(null, empty, true))
        assertTrue(grace.keepOnRead(null, empty, true, retainingDecoder = true))
        now += 4_999
        assertTrue(grace.keep(null, retainingDecoder = true))
        now++
        assertFalse(grace.keepOnRead(null, empty, true, retainingDecoder = true))
        assertFalse(grace.keepOnRead(null, snapshot("speaker"), true, retainingDecoder = true))
        assertFalse(grace.keepOnRead(null, empty, false, retainingDecoder = true))
    }
}
