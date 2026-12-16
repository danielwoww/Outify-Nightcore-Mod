package cc.tomko.outify.core.spirc

/** One retry per observed outage after a working session. Native retries take priority. */
internal class NetworkRecovery {
    private var started = false
    private var interrupted = false
    private var rebuilding = false

    fun update(online: Boolean, runtime: SpircState, enabled: Boolean): Boolean {
        if (runtime == SpircState.Ready) started = true
        if (runtime == SpircState.Stopped) started = false
        if (!enabled || !started || (online && rebuilding && runtime == SpircState.Ready)) {
            interrupted = false
        } else if (!online) {
            interrupted = true
        }
        rebuilding = runtime == SpircState.Rebuilding
        return interrupted && online && runtime == SpircState.Failed
    }

    fun consume(): Boolean {
        val pending = interrupted
        interrupted = false
        return pending
    }
}
