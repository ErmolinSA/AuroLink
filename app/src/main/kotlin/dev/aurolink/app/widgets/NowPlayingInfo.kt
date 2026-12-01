package dev.aurolink.app.widgets

/**
 * The phone's current media session, as last reported by
 * [MediaListenerService]. A plain volatile holder (same pattern as
 * `CarScreenInfo`/`ConnectionStateHolder`) rather than anything
 * Lifecycle-aware -- the car home screen just polls it on a timer.
 */
object NowPlayingInfo {
    data class Snapshot(val title: String?, val artist: String?, val isPlaying: Boolean) {
        fun summary(): String? {
            val t = title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val a = artist?.trim()?.takeIf { it.isNotEmpty() }
            return if (a != null) "$t — $a" else t
        }
    }

    @Volatile
    private var state: Snapshot? = null

    val title: String? get() = state?.title
    val artist: String? get() = state?.artist
    val isPlaying: Boolean get() = state?.isPlaying == true

    fun snapshot(): Snapshot? = state

    fun update(title: String?, artist: String?, isPlaying: Boolean) {
        val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() }
        val cleanArtist = artist?.trim()?.takeIf { it.isNotEmpty() }
        state = if (cleanTitle == null) null else Snapshot(cleanTitle, cleanArtist, isPlaying)
    }

    fun clear() {
        state = null
    }

    /** Null when nothing's playing/paused with known metadata. */
    fun summary(): String? = state?.summary()
}
