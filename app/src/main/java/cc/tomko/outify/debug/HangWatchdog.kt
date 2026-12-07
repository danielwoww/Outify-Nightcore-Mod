package cc.tomko.outify.debug

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * Debug-only: logs the main thread's stack whenever it stops responding.
 *
 * A background thread posts a no-op to the main looper every [PING_MS]. If it hasn't run after
 * [BLOCKED_MS], the main thread's stack is logged under tag `OutifyHang`, again every
 * [REPEAT_MS] while it stays blocked, and the total stall time once it recovers.
 *
 * Read with: `adb logcat -s OutifyHang`
 */
object HangWatchdog {
    private const val TAG = "OutifyHang"
    private const val PING_MS = 250L
    private const val BLOCKED_MS = 700L
    private const val REPEAT_MS = 2_000L

    @Volatile private var lastPong = SystemClock.uptimeMillis()
    @Volatile private var started = false

    fun start() {
        if (started) return
        started = true
        val main = Handler(Looper.getMainLooper())
        val mainThread = Looper.getMainLooper().thread

        Thread({
            var stallStart = 0L
            var lastDump = 0L
            while (true) {
                main.post { lastPong = SystemClock.uptimeMillis() }
                try {
                    Thread.sleep(PING_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }

                val now = SystemClock.uptimeMillis()
                if (now - lastPong >= BLOCKED_MS) {
                    if (stallStart == 0L) stallStart = lastPong
                    if (now - lastDump >= REPEAT_MS) {
                        lastDump = now
                        val stack = mainThread.stackTrace.joinToString("\n") { "    at $it" }
                        Log.w(TAG, "main thread blocked for ${now - stallStart} ms:\n$stack")
                    }
                } else if (stallStart != 0L) {
                    Log.w(TAG, "main thread recovered after ${lastPong - stallStart} ms")
                    stallStart = 0L
                    lastDump = 0L
                }
            }
        }, "outify-hang-watchdog").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
        Log.i(TAG, "hang watchdog started (threshold ${BLOCKED_MS} ms)")
    }

    /** In debug builds, logs how long [block] took, and on which thread, when it is slower than [warnMs]. */
    inline fun <T> timed(label: String, warnMs: Long = 0L, block: () -> T): T {
        val start = SystemClock.uptimeMillis()
        try {
            return block()
        } finally {
            val took = SystemClock.uptimeMillis() - start
            if (cc.tomko.outify.BuildConfig.DEBUG && took >= warnMs) {
                Log.d("OutifyTiming", "$label took $took ms on ${Thread.currentThread().name}")
            }
        }
    }
}
