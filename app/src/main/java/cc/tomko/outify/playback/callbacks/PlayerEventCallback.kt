package cc.tomko.outify.playback.callbacks

/**
 * Callback for all implemented PlayerEvent callbacks
 */
interface PlayerEventCallback {
    /**
     * Track or Episode
     */
    fun onTrackChange(spotify_uri: String, json: String)
    fun onPositionUpdate(spotify_uri: String, position_ms: Long, json: String)
    fun onPlayingStatus(playing: Boolean)
    fun onShuffleChanged(shuffle: Boolean)
    fun onRepeatChanged(context: Boolean, track: Boolean)

    /**
     * What the output has buffered no longer belongs to what plays next: a seek, or a track
     * change that is not the previous track running out.
     */
    fun onOutputDiscontinuity()

    /** The native player stopped (end of the queue): let buffered audio play out. */
    fun onPlaybackStopped()
}
