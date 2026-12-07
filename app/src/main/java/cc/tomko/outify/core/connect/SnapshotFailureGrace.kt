package cc.tomko.outify.core.connect

/**
 * Decides whether a failed Connect snapshot read may keep the last snapshot.
 *
 * A Dealer reconnect empties librespot's device roster until the new connection
 * answers, usually within a second. Clearing a local snapshot for that moment
 * mutes output while the native player keeps decoding, which skipped tracks.
 * Only a local snapshot is kept, and only for [windowMs] of continuous failure.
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

    /** Returns true when [last] should be kept despite this failed read. */
    fun keep(last: ConnectPlayback?): Boolean {
        if (last?.isLocal != true) {
            failingSinceMs = null
            return false
        }
        val now = clock()
        val since = failingSinceMs ?: now.also { failingSinceMs = it }
        return now - since < windowMs
    }
}
