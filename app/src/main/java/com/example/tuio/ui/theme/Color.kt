package com.example.tuio.ui.theme

import androidx.compose.ui.graphics.Color

// Dark palette inspired by modern messaging apps, with Kumo's teal accent.
val ChatBackground = Color(0xFF0B141A)   // chat background
val SurfaceColor = Color(0xFF111B21)     // lists, screens
val Bar = Color(0xFF1F2C34)              // bars, text field, incoming bubbles
/** Top bar of secure chats (Tor only): dark red, recognizable at a glance. */
val SecureBar = Color(0xFF6E1F2B)
val Accent = Color(0xFF00A884)           // verde TuIo: FAB, pulsanti, badge
val AccentDark = Color(0xFF005C4B)       // bolle in uscita
val TextPrimary = Color(0xFFE9EDEF)
val TextSecondary = Color(0xFF8696A0)
val Divider = Color(0xFF222D34)
val Tick = Color(0xFF53BDEB)             // delivery ticks
val SecurityBanner = Color(0xFF182229)   // "end-to-end encrypted" notice
val SecurityText = Color(0xFFFFD279)
val Danger = Color(0xFFF15C6D)

/** Avatar colors, picked stably from the contact's name. */
val AvatarColors = listOf(
    Color(0xFF00A884), Color(0xFF53BDEB), Color(0xFFA791FF), Color(0xFFFF8A8C),
    Color(0xFFFFB86C), Color(0xFF25D366), Color(0xFF02A698), Color(0xFFE26AB6),
)
