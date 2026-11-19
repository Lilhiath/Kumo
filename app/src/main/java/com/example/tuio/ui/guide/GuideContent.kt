package com.example.tuio.ui.guide

import androidx.annotation.ArrayRes
import androidx.annotation.StringRes
import com.example.tuio.R

/**
 * Una pagina della guida. I testi sono risorse tradotte (res/values-xx/strings_guide.xml e
 * strings_quickguide.xml). [warning] = riquadro rosso di avvertenza; [note] = riquadro neutro.
 */
data class GuidePage(
    val icon: String,
    @StringRes val title: Int,
    @StringRes val intro: Int,
    @ArrayRes val points: Int,
    @StringRes val warning: Int? = null,
    @StringRes val note: Int? = null,
)

/**
 * Mini guida del primo avvio: 3 pagine, l'essenziale con l'accento sulla sicurezza. La guida
 * completa ([GUIDE_PAGES]) resta in Menu → Guida e sicurezza e in Impostazioni.
 */
val QUICK_GUIDE_PAGES = listOf(
    GuidePage("🔐", R.string.quick_welcome_title, R.string.quick_welcome_intro, R.array.quick_welcome_points),
    GuidePage("🤝", R.string.quick_chat_title, R.string.quick_chat_intro, R.array.quick_chat_points),
    GuidePage(
        "🛡️", R.string.quick_rules_title, R.string.quick_rules_intro, R.array.quick_rules_points,
        note = R.string.quick_full_guide_note,
    ),
)

/** Guida completa: dal menu e dalle Impostazioni. */
val GUIDE_PAGES = listOf(
    GuidePage("🔐", R.string.guide_welcome_title, R.string.guide_welcome_intro, R.array.guide_welcome_points),
    GuidePage("🛰️", R.string.guide_noserver_title, R.string.guide_noserver_intro, R.array.guide_noserver_points),
    GuidePage(
        "🔒", R.string.guide_encrypted_title, R.string.guide_encrypted_intro, R.array.guide_encrypted_points,
        R.string.guide_encrypted_warning,
    ),
    GuidePage("🤝", R.string.guide_connect_title, R.string.guide_connect_intro, R.array.guide_connect_points),
    GuidePage("🗣️", R.string.guide_code_title, R.string.guide_code_intro, R.array.guide_code_points),
    GuidePage("🕶️", R.string.guide_modes_title, R.string.guide_modes_intro, R.array.guide_modes_points),
    GuidePage("📨", R.string.guide_decide_title, R.string.guide_decide_intro, R.array.guide_decide_points),
    GuidePage("💶", R.string.guide_costs_title, R.string.guide_costs_intro, R.array.guide_costs_points),
    GuidePage(
        "📁", R.string.guide_files_title, R.string.guide_files_intro, R.array.guide_files_points,
        R.string.guide_files_warning,
    ),
    GuidePage("👥", R.string.guide_groups_title, R.string.guide_groups_intro, R.array.guide_groups_points),
    GuidePage("💬", R.string.guide_chatfeat_title, R.string.guide_chatfeat_intro, R.array.guide_chatfeat_points),
    GuidePage(
        "💾", R.string.guide_backup_title, R.string.guide_backup_intro, R.array.guide_backup_points,
        R.string.guide_backup_warning,
    ),
    GuidePage("💡", R.string.guide_know_title, R.string.guide_know_intro, R.array.guide_know_points),
)
