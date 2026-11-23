package com.example.tuio.ui.theme

import androidx.compose.ui.graphics.Color

// Palette scura ispirata alle app di messaggistica moderne, con accento verde-acqua TuIo.
val ChatBackground = Color(0xFF0B141A)   // sfondo delle chat
val SurfaceColor = Color(0xFF111B21)     // liste, schermate
val Bar = Color(0xFF1F2C34)              // barre, campo di testo, bolle in arrivo
/** Barra in alto delle chat sicure (solo Tor): rosso scuro, si riconosce a colpo d'occhio. */
val SecureBar = Color(0xFF6E1F2B)
val Accent = Color(0xFF00A884)           // verde TuIo: FAB, pulsanti, badge
val AccentDark = Color(0xFF005C4B)       // bolle in uscita
val TextPrimary = Color(0xFFE9EDEF)
val TextSecondary = Color(0xFF8696A0)
val Divider = Color(0xFF222D34)
val Tick = Color(0xFF53BDEB)             // spunte di consegna
val SecurityBanner = Color(0xFF182229)   // avviso "cifrato end-to-end"
val SecurityText = Color(0xFFFFD279)
val Danger = Color(0xFFF15C6D)

/** Colori degli avatar, scelti in modo stabile dal nome del contatto. */
val AvatarColors = listOf(
    Color(0xFF00A884), Color(0xFF53BDEB), Color(0xFFA791FF), Color(0xFFFF8A8C),
    Color(0xFFFFB86C), Color(0xFF25D366), Color(0xFF02A698), Color(0xFFE26AB6),
)
