package dev.nucleusframework.media.control

/** How the player repeats, mirroring the MPRIS `LoopStatus` values. */
public enum class MediaLoopStatus {
    /** Playback stops when there are no more tracks. */
    NONE,

    /** The current track repeats. */
    TRACK,

    /** The whole playlist repeats. */
    PLAYLIST,
}

/**
 * The repeat and shuffle modes of the media player.
 *
 * @property loopStatus The repeat mode, or null to leave it as last published.
 * @property shuffle Whether playback order is shuffled, or null to leave it as last published.
 */
public data class MediaPlaybackModes(
    val loopStatus: MediaLoopStatus? = null,
    val shuffle: Boolean? = null,
)

/**
 * Mode changes requested by the OS media controls. Kept apart from [MediaControlEvent] so that
 * exhaustive `when` expressions over that class keep compiling.
 */
public sealed class MediaPlaybackModeRequest {
    /** Request to set the repeat mode. */
    public data class SetLoopStatus(
        val loopStatus: MediaLoopStatus,
    ) : MediaPlaybackModeRequest()

    /** Request to turn shuffle on or off. */
    public data class SetShuffle(
        val shuffle: Boolean,
    ) : MediaPlaybackModeRequest()
}
