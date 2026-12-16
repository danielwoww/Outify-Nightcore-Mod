package cc.tomko.outify.core.connect

/**
 * Decides whether a failed Connect snapshot read may keep the last snapshot.
 *
 * A Dealer reconnect empties librespot's device roster until the new connection
 * answers, usually within a second. Clearing a local snapshot for that moment
 * mutes output while the native player keeps decoding, which skipped tracks.
 * Only local playback is protected, for at most [windowMs] of continuous failure.
 */
class SnapshotFailureGrace(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    companion object {
        const val DEFAULT_WINDOW_MS = 5_000L
    }

    private var failingSinceMs: Long? = null

    /** A successful read or an explicit clear ends the failure streak. */
    fun reset() {
        failingSinceMs = null
    }

    /** An empty roster during reconnect is as inconclusive as a failed read.
     * Never mask a named device, runtime replacement or native deactivation. */
    fun keepOnRead(
        last: ConnectPlayback?,
        next: ConnectPlayback,
        localAllowed: Boolean,
        retainingDecoder: Boolean = false,
    ): Boolean {
        if (retainingDecoder && localAllowed && last == null && next.target.deviceId.isBlank()) {
            return withinWindow()
        }
        if (localAllowed && next.target.deviceId.isBlank() && last != null &&
            last.target.session == next.target.session && last.target.runtime == next.target.runtime &&
            last.localDeviceId == next.localDeviceId && !last.isRemote
        ) {
            // A local load may be accepted while both polls still name no device.
            // Keep the existing local generation without inventing a Connect target.
            return withinWindow()
        }
        reset()
        return false
    }

    /** Returns true when [last] should be kept despite this failed read. */
    fun keep(last: ConnectPlayback?, retainingDecoder: Boolean = false): Boolean {
        if (last == null && retainingDecoder) return withinWindow()
        if (last?.isLocal != true) {
            failingSinceMs = null
            return false
        }
        return withinWindow()
    }

    private fun withinWindow(): Boolean {
        val now = clock()
        val since = failingSinceMs ?: now.also { failingSinceMs = it }
        return now - since < windowMs
    }
}
