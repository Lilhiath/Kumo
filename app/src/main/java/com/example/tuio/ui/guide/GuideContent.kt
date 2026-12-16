package com.example.tuio.ui.guide

import androidx.annotation.ArrayRes
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.vector.ImageVector
import com.example.tuio.R
import com.example.tuio.ui.settings.SettingsIcons

/**
 * A guide page. Texts are translated resources (res/values-xx/strings_guide.xml and
 * strings_quickguide.xml), without emoji. [icon] = line icon at the top of the page;
 * [warning] = red warning box; [note] = neutral box.
 */
data class GuidePage(
    val icon: ImageVector,
    @StringRes val title: Int,
    @StringRes val intro: Int,
    @ArrayRes val points: Int,
    @StringRes val warning: Int? = null,
    @StringRes val note: Int? = null,
)

/**
 * First-launch mini guide: 3 pages, the essentials with a focus on security. The full guide
 * ([GUIDE_PAGES]) stays in Menu → Guide and security and in Settings.
 */
val QUICK_GUIDE_PAGES: List<GuidePage> by lazy {
    listOf(
        GuidePage(SettingsIcons.Shield, R.string.quick_welcome_title, R.string.quick_welcome_intro, R.array.quick_welcome_points),
        GuidePage(SettingsIcons.Chats, R.string.quick_chat_title, R.string.quick_chat_intro, R.array.quick_chat_points),
        GuidePage(
            SettingsIcons.Lock, R.string.quick_rules_title, R.string.quick_rules_intro, R.array.quick_rules_points,
            note = R.string.quick_full_guide_note,
        ),
    )
}

/** Full guide: from the menu and from Settings. */
val GUIDE_PAGES: List<GuidePage> by lazy {
    listOf(
        GuidePage(SettingsIcons.Shield, R.string.guide_welcome_title, R.string.guide_welcome_intro, R.array.guide_welcome_points),
        GuidePage(SettingsIcons.Storage, R.string.guide_noserver_title, R.string.guide_noserver_intro, R.array.guide_noserver_points),
        GuidePage(
            SettingsIcons.Lock, R.string.guide_encrypted_title, R.string.guide_encrypted_intro, R.array.guide_encrypted_points,
            R.string.guide_encrypted_warning,
        ),
        GuidePage(
            SettingsIcons.Key, R.string.guide_pin_title, R.string.guide_pin_intro, R.array.guide_pin_points,
            R.string.guide_pin_warning,
        ),
        GuidePage(SettingsIcons.Link, R.string.guide_connect_title, R.string.guide_connect_intro, R.array.guide_connect_points),
        GuidePage(SettingsIcons.Key, R.string.guide_code_title, R.string.guide_code_intro, R.array.guide_code_points),
        GuidePage(SettingsIcons.Language, R.string.guide_modes_title, R.string.guide_modes_intro, R.array.guide_modes_points),
        GuidePage(
            SettingsIcons.Bridge, R.string.guide_bridges_title, R.string.guide_bridges_intro, R.array.guide_bridges_points,
            note = R.string.guide_bridges_note,
        ),
        GuidePage(SettingsIcons.Person, R.string.guide_decide_title, R.string.guide_decide_intro, R.array.guide_decide_points),
        GuidePage(SettingsIcons.Ticket, R.string.guide_costs_title, R.string.guide_costs_intro, R.array.guide_costs_points),
        GuidePage(
            SettingsIcons.Image, R.string.guide_files_title, R.string.guide_files_intro, R.array.guide_files_points,
            R.string.guide_files_warning,
        ),
        GuidePage(SettingsIcons.Groups, R.string.guide_groups_title, R.string.guide_groups_intro, R.array.guide_groups_points),
        GuidePage(SettingsIcons.Chats, R.string.guide_chatfeat_title, R.string.guide_chatfeat_intro, R.array.guide_chatfeat_points),
        GuidePage(SettingsIcons.Phone, R.string.guide_calls_title, R.string.guide_calls_intro, R.array.guide_calls_points),
        GuidePage(
            SettingsIcons.Backup, R.string.guide_backup_title, R.string.guide_backup_intro, R.array.guide_backup_points,
            R.string.guide_backup_warning,
        ),
        GuidePage(
            SettingsIcons.Report, R.string.guide_report_title, R.string.guide_report_intro, R.array.guide_report_points,
            note = R.string.guide_report_note,
        ),
        GuidePage(SettingsIcons.Guide, R.string.guide_know_title, R.string.guide_know_intro, R.array.guide_know_points),
    )
}
