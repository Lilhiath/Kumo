package com.example.tuio.net

/**
 * Whether the app is on screen (foreground) or not. With the app open, connections with contacts
 * stay alive longer, so the messages of a conversation arrive right away without rebuilding the
 * Tor path every time; in the background they close soon to save battery.
 */
object AppVisibility {
    @Volatile var foreground: Boolean = false
        private set

    fun set(visible: Boolean) {
        foreground = visible
    }
}
