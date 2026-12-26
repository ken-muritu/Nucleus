package dev.nucleusframework.media.control

import dev.nucleusframework.core.runtime.ExecutableRuntime
import dev.nucleusframework.core.runtime.NucleusApp
import dev.nucleusframework.core.runtime.NucleusUiThread
import dev.nucleusframework.core.runtime.Platform
import dev.nucleusframework.media.control.linux.NativeLinuxBridge
import dev.nucleusframework.media.control.macos.NativeMacOsBridge
import dev.nucleusframework.media.control.windows.NativeWindowsBridge
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Entry point for OS-level media controls.
 *
 * Supported backends:
 *  - Linux: MPRIS D-Bus (`org.mpris.MediaPlayer2.<name>`)
 *  - macOS: MPNowPlayingInfoCenter + MPRemoteCommandCenter (Control Center / Now Playing)
 *  - Windows: System Media Transport Controls (SMTC / WinRT)
 *
 * Events dispatched to the callback are delivered on the host's UI thread
 * (the Tao main thread under Nucleus, the AWT EDT in a plain Swing /
 * Compose Desktop host).
 */
public object MediaControlService {
    private val json = Json { ignoreUnknownKeys = true }

    private val backend: Backend =
        when (Platform.Current) {
            Platform.Linux -> LinuxBackend.takeIf { it.isLoaded } ?: NoopBackend
            Platform.MacOS -> MacOsBackend.takeIf { it.isLoaded } ?: NoopBackend
            Platform.Windows -> WindowsBackend.takeIf { it.isLoaded } ?: NoopBackend
            else -> NoopBackend
        }

    /**
     * Returns `true` if the native backend loaded successfully on the current OS.
     * Always returns `false` on Windows and unsupported platforms.
     */
    public fun isAvailable(): Boolean = backend !== NoopBackend

    @Volatile
    private var modeListener: ((MediaPlaybackModeRequest) -> Unit)? = null

    /**
     * Configure the media player identity.
     *
     * On Linux, registers the MPRIS D-Bus name (format `org.mpris.MediaPlayer2.<name>`).
     * On macOS, this is a no-op — identity is derived from the host app bundle.
     *
     * @param dbusName The D-Bus bus name (Linux only). Defaults to
     *                 `org.mpris.MediaPlayer2.<suffix>` where the suffix is [NucleusApp.appId]
     *                 sanitized into a legal D-Bus name (characters outside `[A-Za-z0-9_-]`
     *                 replaced, digit-leading elements prefixed). An explicit value is used as-is;
     *                 if it is not a valid D-Bus name, MPRIS registration is skipped and
     *                 [attach] returns without blocking.
     * @param displayName The human-readable name shown in the system media center.
     *                    Defaults to [NucleusApp.appName] or `"Nucleus App"`.
     */
    public fun configure(
        dbusName: String = "org.mpris.MediaPlayer2.${sanitizeMprisSuffix(NucleusApp.appId)}",
        displayName: String = NucleusApp.appName ?: "Nucleus App",
    ) {
        backend.configure(dbusName, displayName)
    }

    /**
     * Update the metadata shown in the system media center.
     * Call whenever the track changes.
     * On Linux, title, artist and album identify the track. Updating only duration
     * or cover art preserves its MPRIS track ID. Tracks with identical title,
     * artist and album cannot be distinguished by this API.
     */
    public fun setMetadata(metadata: MediaMetadata) {
        backend.setMetadata(
            title = metadata.title,
            artist = metadata.artist,
            album = metadata.album,
            coverUrl = metadata.coverUrl,
            durationMs = metadata.duration ?: -1L,
        )
    }

    /**
     * Update the playback state shown in the system media center.
     * Call on play/pause/stop, seeks and periodically to correct the position.
     *
     * On Linux, Position advances at the backend's fixed rate of 1.0 while playing,
     * even without further calls. A position correction emits Seeked only when it
     * differs from the predicted position by more than 100 ms. After an MPRIS seek
     * request, the next supplied position emits Seeked even for a smaller change.
     */
    public fun setPlaybackState(state: MediaPlaybackState) {
        backend.setPlaybackState(
            status = state.status.ordinal,
            positionMs = state.positionMs ?: -1L,
        )
    }

    /**
     * Update the player volume shown in the system media center.
     *
     * @param volume Volume level in the range 0.0–1.0.
     *
     * Note: on macOS this is a no-op (no per-app volume channel in Now Playing).
     */
    public fun setVolume(volume: Double) {
        backend.setVolume(volume.coerceIn(0.0, 1.0))
    }

    /**
     * Publish the repeat and shuffle modes. Linux (MPRIS) only; a no-op on macOS and Windows.
     *
     * MPRIS `LoopStatus` and `Shuffle` are optional: each one is exposed to clients only once a
     * non-null value has been published, so players that never call this show no such controls.
     * A client's change is reported to [setPlaybackModeListener]; publish the new value here once
     * it is applied.
     */
    public fun setPlaybackModes(modes: MediaPlaybackModes) {
        backend.setPlaybackModes(
            loopStatus = modes.loopStatus?.ordinal ?: -1,
            shuffle = modes.shuffle?.let { if (it) 1 else 0 } ?: -1,
        )
    }

    /**
     * Listen for repeat and shuffle changes requested by the OS (Linux only). Requests arrive on
     * the UI thread while [attach] is active. Pass null to remove the listener; [detach] also does.
     */
    public fun setPlaybackModeListener(listener: ((MediaPlaybackModeRequest) -> Unit)?) {
        modeListener = listener
    }

    /**
     * Listen for control events from the OS (play, pause, seek, next, previous...).
     *
     * The callback is dispatched on the host's UI thread — safe to mutate Compose state directly.
     * Only one listener is active at a time; calling attach replaces any previous listener.
     *
     * Events emitted per platform:
     *  - Linux (MPRIS): Play, Pause, Toggle, Next, Previous, Stop, SeekBy, SetPosition, SetVolume, OpenUri, Raise, Quit
     *  - macOS (Remote Command Center): Play, Pause, Toggle, Next, Previous, Stop, SetPosition
     *  - Windows (SMTC): Play, Pause, Next, Previous, Stop, SeekBy, SetPosition
     */
    public fun attach(callback: (MediaControlEvent) -> Unit) {
        backend.attach { raw ->
            val dto = runCatching { json.decodeFromString<EventDto>(raw) }.getOrNull() ?: return@attach
            val request = dto.modeRequest()
            if (request != null) {
                NucleusUiThread.post { modeListener?.invoke(request) }
                return@attach
            }
            val event = parseEvent(dto) ?: return@attach
            NucleusUiThread.post { callback(event) }
        }
    }

    /**
     * Detach the listener and unregister from the platform media center.
     * No further events will be dispatched.
     */
    public fun detach() {
        backend.detach()
        modeListener = null
    }

    @Serializable
    private data class EventDto(
        val type: String,
        val offsetUs: Long? = null,
        val positionUs: Long? = null,
        val volume: Double? = null,
        val uri: String? = null,
        val loopStatus: String? = null,
        val shuffle: Boolean? = null,
    ) {
        fun modeRequest(): MediaPlaybackModeRequest? =
            when (type) {
                "set_loop_status" ->
                    MediaLoopStatus.entries
                        .firstOrNull { it.name.equals(loopStatus, ignoreCase = true) }
                        ?.let { MediaPlaybackModeRequest.SetLoopStatus(it) }

                "set_shuffle" -> shuffle?.let { MediaPlaybackModeRequest.SetShuffle(it) }

                else -> null
            }
    }

    private fun parseEvent(dto: EventDto): MediaControlEvent? =
        when (dto.type) {
            "play" -> MediaControlEvent.Play
            "pause" -> MediaControlEvent.Pause
            "toggle" -> MediaControlEvent.Toggle
            "next" -> MediaControlEvent.Next
            "previous" -> MediaControlEvent.Previous
            "stop" -> MediaControlEvent.Stop
            "seek" -> dto.offsetUs?.let { MediaControlEvent.SeekBy(it / MICROS_PER_MS) }
            "set_position" -> dto.positionUs?.let { MediaControlEvent.SetPosition(it / MICROS_PER_MS) }
            "set_volume" -> dto.volume?.let { MediaControlEvent.SetVolume(it) }
            "open_uri" -> dto.uri?.let { MediaControlEvent.OpenUri(it) }
            "raise" -> MediaControlEvent.Raise
            "quit" -> MediaControlEvent.Quit
            else -> null
        }

    private const val MICROS_PER_MS = 1000L

    // "org.mpris.MediaPlayer2." + suffix must stay under the 255-char D-Bus name limit.
    private const val MAX_MPRIS_SUFFIX_LENGTH = 200
    private val dbusIllegalChars = Regex("[^A-Za-z0-9_-]")

    /**
     * Builds a legal D-Bus name suffix from an arbitrary application id: within each
     * dot-separated element, illegal characters (e.g. spaces) become `_` and elements
     * starting with a digit get a `_` prefix; empty elements are dropped.
     */
    internal fun sanitizeMprisSuffix(appId: String): String =
        appId
            .split('.')
            .filter { it.isNotEmpty() }
            .joinToString(".") { element ->
                val cleaned = element.replace(dbusIllegalChars, "_")
                if (cleaned.first().isDigit()) "_$cleaned" else cleaned
            }.take(MAX_MPRIS_SUFFIX_LENGTH)
            .trimEnd('.')
            .ifEmpty { "NucleusApp" }

    // ---- Backend abstraction ------------------------------------------------

    private interface Backend {
        val isLoaded: Boolean

        fun configure(
            dbusName: String,
            displayName: String,
        )

        fun setMetadata(
            title: String?,
            artist: String?,
            album: String?,
            coverUrl: String?,
            durationMs: Long,
        )

        fun setPlaybackState(
            status: Int,
            positionMs: Long,
        )

        fun setVolume(volume: Double)

        fun setPlaybackModes(
            loopStatus: Int,
            shuffle: Int,
        ) = Unit

        fun attach(rawCallback: (String) -> Unit)

        fun detach()
    }

    private object LinuxBackend : Backend {
        override val isLoaded: Boolean get() = NativeLinuxBridge.isLoaded

        override fun configure(
            dbusName: String,
            displayName: String,
        ) = NativeLinuxBridge.nativeConfigure(dbusName, displayName)

        override fun setMetadata(
            title: String?,
            artist: String?,
            album: String?,
            coverUrl: String?,
            durationMs: Long,
        ) = NativeLinuxBridge.nativeSetMetadata(title, artist, album, coverUrl, durationMs)

        override fun setPlaybackState(
            status: Int,
            positionMs: Long,
        ) = NativeLinuxBridge.nativeSetPlaybackState(status, positionMs)

        override fun setVolume(volume: Double) = NativeLinuxBridge.nativeSetVolume(volume)

        override fun setPlaybackModes(
            loopStatus: Int,
            shuffle: Int,
        ) = NativeLinuxBridge.nativeSetPlaybackModes(loopStatus, shuffle)

        override fun attach(rawCallback: (String) -> Unit) {
            NativeLinuxBridge.attach(rawCallback)
        }

        override fun detach() = NativeLinuxBridge.detach()
    }

    private object MacOsBackend : Backend {
        override val isLoaded: Boolean get() = NativeMacOsBridge.isLoaded

        override fun configure(
            dbusName: String,
            displayName: String,
        ) = NativeMacOsBridge.nativeConfigure(dbusName, displayName)

        override fun setMetadata(
            title: String?,
            artist: String?,
            album: String?,
            coverUrl: String?,
            durationMs: Long,
        ) = NativeMacOsBridge.nativeSetMetadata(title, artist, album, coverUrl, durationMs)

        override fun setPlaybackState(
            status: Int,
            positionMs: Long,
        ) = NativeMacOsBridge.nativeSetPlaybackState(status, positionMs)

        override fun setVolume(volume: Double) = NativeMacOsBridge.nativeSetVolume(volume)

        override fun attach(rawCallback: (String) -> Unit) {
            NativeMacOsBridge.attach(rawCallback)
        }

        override fun detach() = NativeMacOsBridge.detach()
    }

    private object WindowsBackend : Backend {
        override val isLoaded: Boolean get() = NativeWindowsBridge.isLoaded

        override fun configure(
            dbusName: String,
            displayName: String,
        ) {
            // Windows needs the same AUMID the Nucleus plugin stamps on the
            // Start Menu shortcut ("com.app.<packageName>") so SMTC resolves
            // it to the app icon + display name. For APPX packages the
            // package manifest provides the identity — pass empty to let
            // Windows use it instead of overriding.
            val aumid = if (ExecutableRuntime.isAppX()) "" else NucleusApp.aumid
            NativeWindowsBridge.nativeConfigure(aumid, displayName)
        }

        override fun setMetadata(
            title: String?,
            artist: String?,
            album: String?,
            coverUrl: String?,
            durationMs: Long,
        ) = NativeWindowsBridge.nativeSetMetadata(title, artist, album, coverUrl, durationMs)

        override fun setPlaybackState(
            status: Int,
            positionMs: Long,
        ) = NativeWindowsBridge.nativeSetPlaybackState(status, positionMs)

        override fun setVolume(volume: Double) = NativeWindowsBridge.nativeSetVolume(volume)

        override fun attach(rawCallback: (String) -> Unit) {
            NativeWindowsBridge.attach(rawCallback)
        }

        override fun detach() = NativeWindowsBridge.detach()
    }

    @Suppress("EmptyFunctionBlock")
    private object NoopBackend : Backend {
        override val isLoaded: Boolean get() = false

        override fun configure(
            dbusName: String,
            displayName: String,
        ) = Unit

        override fun setMetadata(
            title: String?,
            artist: String?,
            album: String?,
            coverUrl: String?,
            durationMs: Long,
        ) = Unit

        override fun setPlaybackState(
            status: Int,
            positionMs: Long,
        ) = Unit

        override fun setVolume(volume: Double) = Unit

        override fun attach(rawCallback: (String) -> Unit) = Unit

        override fun detach() = Unit
    }
}
