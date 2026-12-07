package cc.tomko.outify.playback

/**
 * Lets the PCM thread wait, for a bounded time, until local output is open again.
 *
 * librespot's Android sink has no pacing of its own: a blocking AudioTrack write is
 * the only thing that keeps decoding at playback speed. Returning at once while output
 * is muted let the decoder race through whole tracks without sound. Waiting keeps it
 * close to real time; the bound keeps the player thread free to handle commands.
 *
 * Call [signal] after any change that can open the gate.
 */
class OutputGate(
    private val isOpen: () -> Boolean,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private val lock = Object()

    /** Waits up to [timeoutMs] for the gate to open. Returns whether it is open. */
    fun await(timeoutMs: Long): Boolean {
        if (isOpen()) return true
        val deadline = nanoTime() + timeoutMs * 1_000_000L
        synchronized(lock) {
            while (!isOpen()) {
                val leftMs = (deadline - nanoTime()) / 1_000_000L
                if (leftMs <= 0) return false
                lock.wait(leftMs)
            }
        }
        return true
    }

    fun signal() = synchronized(lock) { lock.notifyAll() }
}
