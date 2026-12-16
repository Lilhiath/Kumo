package com.example.tuio.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether the app is on screen (foreground) or not. With the app open, connections with contacts
 * stay alive longer, so the messages of a conversation arrive right away without rebuilding the
 * Tor path every time; in the background they close soon to save battery. The camera of a video
 * call also works only while Kumo is on screen.
 */
object AppVisibility {
    @Volatile var foreground: Boolean = false
        private set

    private val _visible = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    fun set(visible: Boolean) {
        foreground = visible
        _visible.value = visible
    }
}
