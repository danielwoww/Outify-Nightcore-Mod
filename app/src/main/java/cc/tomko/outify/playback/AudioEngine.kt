package cc.tomko.outify.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import androidx.media3.common.util.UnstableApi
import cc.tomko.outify.BuildConfig
import cc.tomko.outify.playback.callbacks.PlayerEventCallback
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max

private const val TAG = "AudioEngine"

/** Debug builds only: one line per buffer decision, to confirm the pause/seek/skip handling. */
private const val FIX_TAG = "OutifyFix"

/** Most PCM held back while output is paused: a few packets, well under a second. */
private const val PENDING_CAPACITY = 16 * 8192
private const val MIN_SPEED = 0.25f
private const val MAX_SPEED = 4f

/**
 * Longest the PCM thread waits per frame for muted output to reopen before dropping it.
 * A frame is under 50 ms of audio, so a muted player advances at well below real time.
 */
private const val MUTED_PCM_WAIT_MS = 200L

/** How often the hang monitor looks at the in-flight write. */
private const val HANG_CHECK_INTERVAL_MS = 1_000L

enum class PcmFormat {
    S16,
}

/**
 * Plays the received PCM audio using modern AudioAttributes/AudioFormat API.
 */
@UnstableApi
class AudioEngine(
    val context: Context,
    eventCallback: PlayerEventCallback,
    private val stateHolder: PlaybackStateHolder,
) {
    @Volatile
    private var audioTrack: AudioTrack? = null
    private var currentSampleRate = -1
    private var currentChannels = -1
    private var currentFormat: PcmFormat? = null

    @Volatile
    private var outputPaused = false

    private fun outputOpen(): Boolean =
        !outputPaused && stateHolder.localPlaybackAllowed && stateHolder.playbackIntent.canPlay

    private val outputGate = OutputGate(::outputOpen)

    private val pcmBuffer = ByteBuffer.allocateDirect(4 * 8192)

    /*
     * Nightcore mode: speed changes tempo AND pitch together (plain resampling,
     * like speeding up a record), instead of Sonic's pitch-preserving time-stretch.
     *
     * Preferred path: let AudioTrack resample natively via setPlaybackRate()
     * (high quality, no CPU or allocations on our side). If the device rejects
     * the requested rate (typically above 2x its native output rate), fall back
     * to a software linear-interpolation resampler that keeps its phase across
     * PCM chunks so there are no clicks at chunk boundaries.
     */
    private var appliedTrackRate = -1
    private var rejectedTrackRate = -1
    private var resampleOut: ByteBuffer = ByteBuffer.allocateDirect(0)
    private var resamplePos = 0.0
    private var resampleHasPrev = false
    private val resamplePrev = ShortArray(8)

    /**
     * PCM that reached this engine but not the track: the rest of a write that pause() cut
     * short, and packets librespot still delivered before it stopped. Written first on resume,
     * so pausing loses no audio. In write mode (position = bytes held); guarded by [writeLock].
     */
    private val pending: ByteBuffer =
        ByteBuffer.allocateDirect(PENDING_CAPACITY).order(ByteOrder.nativeOrder())

    /** Frames handed to the track since it was last flushed; only used for the debug log. */
    @Volatile
    private var framesWritten = 0L

    private val writeLock = ReentrantLock()

    /** Frames written to [track] that it has not played yet. Approximate, for logging. */
    private fun heldFrames(track: AudioTrack): Long = try {
        (framesWritten - (track.playbackHeadPosition.toLong() and 0xFFFFFFFFL)).coerceAtLeast(0)
    } catch (ignored: Exception) {
        -1
    }

    private fun fixLog(message: String) {
        if (BuildConfig.DEBUG) Log.i(FIX_TAG, message)
    }

    private val writeWatchdog = AudioWriteWatchdog<AudioTrack>(
        position = { track ->
            try {
                track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            } catch (ignored: Exception) {
                null
            }
        },
        // pause() wakes the native wait inside a blocking write, so the write returns short.
        interrupt = { track ->
            try {
                track.pause()
            } catch (ignored: Exception) {
                // released or never initialized: nothing is blocked on it
            }
        },
    )

    /**
     * Watches the blocking AudioTrack.write from its own thread. It must not take [writeLock]:
     * [onPcmReady] holds it across the hung write, which is exactly what it has to break.
     */
    private val hangMonitor = Thread({
        while (true) {
            try {
                Thread.sleep(HANG_CHECK_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return@Thread
            }
            val stuckMs = writeWatchdog.check() ?: continue
            Log.w(
                TAG,
                "AudioTrack.write made no playback progress for $stuckMs ms, interrupting it"
            )
        }
    }, "AudioHangMonitor").apply { isDaemon = true }

    init {
        // Registers this class as the PCM callback.
        // Rust stores the GlobalRef and calls the onPcm method
        registerPcmCallback(this, pcmBuffer)

        // Registers callbacks to handle librespot events
        registerPlayerEventListener(eventCallback)

        hangMonitor.start()
    }

    private fun ensureAudioTrack(sampleRate: Int, channels: Int, format: PcmFormat): Boolean {
        writeLock.withLock {
            val existing = audioTrack
            if (existing != null
                && sampleRate == currentSampleRate
                && channels == currentChannels
                && format == currentFormat
                && existing.state == AudioTrack.STATE_INITIALIZED
            ) {
                if (existing.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    fixLog("output restarts: ${heldFrames(existing)} frames kept in the track, ${pending.position()} bytes pending")
                    existing.play()
                }
                return true
            }

            // Otherwise recreate
            releaseAudioTrack()

            val channelMask = when (channels) {
                1 -> AudioFormat.CHANNEL_OUT_MONO
                2 -> AudioFormat.CHANNEL_OUT_STEREO
                else -> {
                    // fallback to stereo for unknown channel counts
                    Log.w(TAG, "Unsupported channel count $channels, falling back to stereo")
                    AudioFormat.CHANNEL_OUT_STEREO
                }
            }

            val encoding = when (format) {
                PcmFormat.S16 -> AudioFormat.ENCODING_PCM_16BIT
            }

            val minBufferSize = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding)
            if (minBufferSize <= 0) {
                Log.e(TAG, "Invalid min buffer size: $minBufferSize")
                return false
            }

            val bytesPerSample = when (encoding) {
                AudioFormat.ENCODING_PCM_16BIT -> 2
                AudioFormat.ENCODING_PCM_8BIT -> 1
                AudioFormat.ENCODING_PCM_FLOAT -> 4
                else -> 2
            }
            val frameSize = bytesPerSample * max(1, channels)
            // Sized for the fastest supported speed: at N x the track drains N times
            // faster, so a 1x-sized buffer (~20 ms) leaves only a few ms of headroom and
            // underruns (crackles/dropouts). Seek and skip flush the track, so the
            // extra size doesn't add control latency; a pause keeps it for the resume.
            val bufferSize = max(minBufferSize, frameSize * 1024) * MAX_SPEED.toInt()

            try {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()

                val formatBuilder = AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(encoding)
                    .setChannelMask(channelMask)
                    .build()

                val newTrack = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(formatBuilder)
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                if (newTrack.state != AudioTrack.STATE_INITIALIZED) {
                    Log.e(TAG, "Failed to initialize AudioTrack: state=${newTrack.state}")
                    newTrack.release()
                    return false
                }

                newTrack.play()

                audioTrack = newTrack
                currentSampleRate = sampleRate
                currentChannels = channels
                currentFormat = format

                Log.d(
                    TAG,
                    "AudioTrack created: sampleRate=$sampleRate, channels=$channels, encoding=$encoding, buffer=$bufferSize"
                )
                return true
            } catch (t: Throwable) {
                Log.e(TAG, "Exception while creating AudioTrack", t)
                return false
            }
        }
    }

    fun releaseAudioTrack() {
        writeLock.withLock {
            resetResampler()
            pending.clear()
            framesWritten = 0
            appliedTrackRate = -1
            rejectedTrackRate = -1
            val t = audioTrack ?: return
            try {
                if (t.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    try {
                        t.stop()
                    } catch (ignored: IllegalStateException) {
                        // ignore - may happen if already stopped
                    }
                } else if (t.playState == AudioTrack.PLAYSTATE_PAUSED) {
                    try {
                        t.stop()
                    } catch (ignored: IllegalStateException) {
                    }
                }
            } catch (ignored: Exception) {
            } finally {
                try {
                    t.release()
                } catch (ignored: Exception) {
                }
                audioTrack = null
                currentSampleRate = -1
                currentChannels = -1
                currentFormat = null
            }
        }
    }

    /**
     * Releases native resources — frees JNI GlobalRefs for PCM callback
     * and player event listener.
     */
    fun releaseNative() {
        hangMonitor.interrupt()
        unregisterPcmCallback()
        unregisterPlayerEventListener()
    }

    /**
     * Stops output and keeps what the track has buffered, so [resume] continues with the very
     * next sample. librespot resumes from its decoder position, which is ahead of the speaker
     * by the track buffer; flushing here used to drop that much audio on every pause.
     * Whatever makes the buffered audio stale calls [flush] instead.
     */
    fun pause() {
        outputPaused = true
        // Never wait for writeLock here: a blocking write may hold it. AudioTrack.pause()
        // makes that write return short, and onPcmReady keeps the rest in [pending].
        val track = audioTrack ?: return
        try {
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                track.pause()
                fixLog("pause without flush: ${heldFrames(track)} frames kept in the track")
            }
        } catch (e: IllegalStateException) {
            Log.w(TAG, "pause() failed", e)
        }
    }

    /** Stops output for good: another device owns playback, so nothing buffered is still valid. */
    fun mute(reason: String) {
        pause()
        flush(reason)
    }

    /**
     * Lets the track play out what it has buffered and then stop: the end of the last track
     * in a queue, which a pause would hold back and a flush would cut.
     */
    fun drain() {
        writeLock.withLock {
            pending.clear()
            val track = audioTrack ?: return
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    fixLog("drain: letting ${heldFrames(track)} buffered frames play out")
                    track.stop()
                    framesWritten = 0
                }
            } catch (e: IllegalStateException) {
                Log.w(TAG, "drain() failed", e)
            }
        }
    }

    fun resume() {
        // Start the track on the next PCM frame, never from a stale status alone.
        if (stateHolder.localPlaybackAllowed && stateHolder.playbackIntent.canPlay) outputPaused =
            false
        outputGate.signal()
    }

    private fun resetResampler() {
        resamplePos = 0.0
        resampleHasPrev = false
    }

    fun setVolume(volume: Float) {
        audioTrack?.setVolume(
            volume.coerceIn(0.0f, AudioTrack.getMaxVolume())
        )
    }

    /**
     * Discards everything buffered: the audio no longer belongs to what plays next (seek,
     * skip, another device taking over). The next PCM frame restarts the track.
     */
    fun flush(reason: String) {
        // Wake a blocking write first, it holds writeLock.
        try {
            audioTrack?.let { if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.pause() }
        } catch (ignored: IllegalStateException) {
        }
        writeLock.withLock { flushLocked(reason) }
    }

    private fun flushLocked(reason: String) {
        resetResampler()
        val pendingBytes = pending.position()
        pending.clear()
        val track = audioTrack ?: return
        try {
            val held = heldFrames(track)
            // flush() only works on a paused or stopped track.
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.pause()
            track.flush()
            framesWritten = 0
            if (held > 0 || pendingBytes > 0) {
                fixLog("flush ($reason): discarded $held frames in the track, $pendingBytes bytes pending")
            }
        } catch (e: IllegalStateException) {
            Log.w(TAG, "flush() failed", e)
        }
    }

    /** Keeps [length] bytes of [source] for the next write. Call under [writeLock]. */
    private fun hold(source: ByteBuffer, offset: Int, length: Int) {
        if (length <= 0) return
        if (pending.remaining() < length) {
            // Output stayed closed while librespot kept decoding: what is buffered is too
            // old to continue from, so start clean when output reopens.
            flushLocked("held audio overflowed while output was closed")
            return
        }
        val slice = source.duplicate()
        slice.limit(offset + length)
        slice.position(offset)
        pending.put(slice)
    }

    /**
     * Marks this class as the one to receive onPcm data
     */
    private external fun registerPcmCallback(callbackPtr: AudioEngine?, buffer: ByteBuffer)

    /**
     * Called from rust trampoline when the PCMBuffer is filled with PCM.
     */
    fun onPcmReady(size: Int, sampleRate: Int, channels: Int) {
        // Hold instead of dropping while muted (see OutputGate); never wait under writeLock,
        // which flush() needs.
        val open = outputGate.await(MUTED_PCM_WAIT_MS)
        writeLock.withLock {
            pcmBuffer.order(ByteOrder.nativeOrder())

            val cap = pcmBuffer.capacity()
            if (size > cap) {
                Log.w(TAG, "pcm size $size > buffer capacity $cap; dropping frame")
                return
            }

            if (!open || !outputOpen()) {
                // Paused on this device: librespot stops within a packet or two, and these
                // packets are the audio right after what the track holds. While another
                // device owns playback they are dropped, as before.
                if (stateHolder.localPlaybackAllowed) hold(pcmBuffer, 0, size)
                return
            }

            if (!ensureAudioTrack(sampleRate, channels, PcmFormat.S16)) {
                Log.w(TAG, "ensureAudioTrack failed - dropping frame")
                return
            }

            try {
                val track = audioTrack ?: run {
                    Log.w(TAG, "audioTrack is null in onPcmReady")
                    return
                }

                val speed = stateHolder.localSpeed.value.coerceIn(MIN_SPEED, MAX_SPEED)
                val frameBytes = 2 * max(1, channels)

                // Audio held back while paused goes out first, in order.
                if (pending.position() > 0) {
                    pending.flip()
                    val heldBytes = pending.limit()
                    val used = emit(pending, heldBytes, track, sampleRate, channels, speed)
                    if (used < 0) {
                        pending.clear()
                        return
                    }
                    val done = used - used % frameBytes
                    if (done < heldBytes) {
                        // Paused again mid-way: keep the rest, then this frame behind it.
                        pending.position(done)
                        pending.compact()
                        hold(pcmBuffer, 0, size)
                        return
                    }
                    pending.clear()
                    fixLog("resume: wrote $heldBytes pending bytes ahead of new audio")
                }

                pcmBuffer.position(0)
                pcmBuffer.limit(size)
                val used = emit(pcmBuffer, size, track, sampleRate, channels, speed)
                if (used in 0 until size) {
                    val done = used - used % frameBytes
                    hold(pcmBuffer, done, size - done)
                }
            } catch (ise: IllegalStateException) {
                Log.e(TAG, "AudioTrack write failed", ise)
            } finally {
                pcmBuffer.position(0)
                pcmBuffer.limit(pcmBuffer.capacity())
            }
        }
    }

    /**
     * Sends [size] bytes of [input] (from index 0) to [track] at the current speed. Returns
     * how many input bytes the track took, or -1 when the track was dropped with the rest.
     * The software resampler cannot give back part of a chunk, so it reports the whole
     * chunk as taken; only the native-rate path can come up short (a pause cut the write).
     */
    private fun emit(
        input: ByteBuffer,
        size: Int,
        track: AudioTrack,
        sampleRate: Int,
        channels: Int,
        speed: Float,
    ): Int {
        val targetRate = if (speed == 1f) sampleRate else (sampleRate * speed).toInt()
        if (applyTrackRate(track, targetRate)) {
            resetResampler()
            input.position(0)
            input.limit(size)
            return writeToTrack(input, size, track)
        }
        // Device can't resample this far natively: play at the source rate and resample
        // in software instead.
        applyTrackRate(track, sampleRate)
        val out = resamplePcmS16(input, size, channels, speed)
        if (out.limit() > 0 && writeToTrack(out, out.limit(), track) < 0) return -1
        return size
    }

    /**
     * Sets the AudioTrack's playback (resampling) rate. Returns false if the
     * device rejects it. Cheap to call per chunk: only touches the track on change.
     */
    private fun applyTrackRate(track: AudioTrack, rate: Int): Boolean {
        if (rate == appliedTrackRate) return true
        if (rate == rejectedTrackRate) return false
        val result = track.setPlaybackRate(rate)
        if (result == AudioTrack.SUCCESS) {
            appliedTrackRate = rate
            return true
        }
        rejectedTrackRate = rate
        Log.w(TAG, "setPlaybackRate($rate) rejected ($result); using software resampler")
        return false
    }

    /**
     * Software fallback: linear-interpolation resampler for interleaved S16 PCM.
     * Reading the input [speed] frames per output frame raises tempo and pitch
     * together. The fractional read position and the last input frame are kept
     * between calls so consecutive chunks join seamlessly. The output buffer is
     * reused to avoid allocating on every PCM callback.
     */
    private fun resamplePcmS16(
        input: ByteBuffer,
        inputSizeBytes: Int,
        channels: Int,
        speed: Float,
    ): ByteBuffer {
        val ch = channels.coerceIn(1, resamplePrev.size)
        val bytesPerFrame = 2 * ch
        val inFrames = inputSizeBytes / bytesPerFrame

        val maxOut = (inFrames / speed).toInt() + 2
        if (resampleOut.capacity() < maxOut * bytesPerFrame) {
            resampleOut = ByteBuffer.allocateDirect(maxOut * bytesPerFrame * 2)
                .order(ByteOrder.nativeOrder())
        }
        val out = resampleOut
        out.clear()
        if (inFrames == 0) {
            out.limit(0)
            return out
        }

        // Frame index -1 refers to the last frame of the previous chunk.
        fun sample(frame: Int, c: Int): Int =
            if (frame < 0) resamplePrev[c].toInt()
            else input.getShort((frame * ch + c) * 2).toInt()

        var pos = if (resampleHasPrev) resamplePos else resamplePos.coerceAtLeast(0.0)
        val step = speed.toDouble()
        val last = inFrames - 1
        while (pos < last && out.remaining() >= bytesPerFrame) {
            val i = kotlin.math.floor(pos).toInt()
            val frac = pos - i
            for (c in 0 until ch) {
                val s0 = sample(i, c)
                val s1 = sample(i + 1, c)
                out.putShort((s0 + (s1 - s0) * frac).toInt().toShort())
            }
            pos += step
        }

        for (c in 0 until ch) resamplePrev[c] = input.getShort((last * ch + c) * 2)
        resampleHasPrev = true
        resamplePos = pos - inFrames // relative to the next chunk, >= -1

        out.flip()
        return out
    }

    /**
     * Writes to [track] under [writeLock]. Returns the bytes written, which is less than
     * [size] when pause() or flush() cut the blocking write short, or -1 when the track is
     * gone: the write hung and was interrupted by the hang monitor (the track is released and
     * the next PCM frame recreates it through [ensureAudioTrack]), or it failed.
     */
    private fun writeToTrack(buffer: ByteBuffer, size: Int, track: AudioTrack): Int {
        writeWatchdog.beginWrite(track)
        var hung = false
        val written = try {
            track.write(buffer, size, AudioTrack.WRITE_BLOCKING)
        } finally {
            hung = writeWatchdog.endWrite(track)
        }
        if (hung) {
            Log.w(
                TAG,
                "AudioTrack.write hung without playback progress ($written / $size bytes), rebuilding the track"
            )
            releaseAudioTrack()
            return -1
        }
        if (written < 0) {
            Log.e(TAG, "AudioTrack.write returned error: $written")
            return -1
        }
        framesWritten += written / (2 * max(1, currentChannels))
        if (written < size) {
            Log.d(TAG, "AudioTrack wrote $written / $size bytes (write cut short by a pause)")
        }
        return written
    }

    /**
     * Registers PlayerEvent listener to FFI.
     * FFI stores the GlobalRef of the callback
     */
    external fun registerPlayerEventListener(callback: PlayerEventCallback);

    /**
     * Unregisters the PCM callback, freeing its JNI GlobalRef
     */
    private external fun unregisterPcmCallback()

    /**
     * Unregisters the player event listener, freeing its JNI GlobalRef
     */
    private external fun unregisterPlayerEventListener()
}
