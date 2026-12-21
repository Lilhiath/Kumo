package app.kumo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties

/**
 * The emoji panel of the composer and of the reactions (the phone uses Android's picker, which
 * doesn't exist here). The emoji are drawn by the system's color emoji font. The recent ones are
 * kept in memory only, for this run of Kumo: nothing about what you write is stored.
 */
object Emoji {
    class Category(val tab: String, val items: List<String>)

    private fun list(s: String) = s.trim().split(Regex("\\s+"))

    val categories: List<Category> = listOf(
        Category("😀", list("""
            😀 😃 😄 😁 😆 😅 🤣 😂 🙂 🙃 😉 😊 😇 🥰 😍 🤩 😘 😗 😚 😙 😋 😛 😜 🤪 😝 🤑 🤗 🤭 🤫 🤔
            🤐 🤨 😐 😑 😶 😏 😒 🙄 😬 😮‍💨 🤥 😌 😔 😪 🤤 😴 😷 🤒 🤕 🤢 🤮 🥵 🥶 🥴 😵 🤯 🤠 🥳 😎 🤓
            🧐 😕 😟 🙁 😮 😯 😲 😳 🥺 😦 😧 😨 😰 😥 😢 😭 😱 😖 😣 😞 😓 😩 😫 🥱 😤 😡 😠 🤬 😈 👿
            💀 💩 🤡 👻 👽 🤖 😺 😸 😹 😻 😼 😽 🙀 😿 😾
        """)),
        Category("👍", list("""
            👍 👎 👌 🤌 🤏 ✌️ 🤞 🤟 🤘 🤙 👈 👉 👆 👇 ☝️ ✋ 🤚 🖐️ 🖖 👋 👏 🙌 👐 🤲 🤝 🙏 ✍️ 💪 🦾 👀
            👁️ 👅 👄 🧠 🫀 👶 🧒 👦 👧 🧑 👨 👩 🧓 👴 👵 🙋 🙇 🤦 🤷 💁 🙅 🙆 🧑‍💻 🧑‍🍳 🧑‍🎓 🧑‍🏫 🧑‍⚕️ 👮 🕵️ 🥷
        """)),
        Category("❤️", list("""
            ❤️ 🧡 💛 💚 💙 💜 🖤 🤍 🤎 💔 ❤️‍🔥 ❣️ 💕 💞 💓 💗 💖 💘 💝 💟 💋 💯 💢 💥 💫 💦 💨 🕳️ 💬 💭
            💤 ✨ 🔥 ⭐ 🌟 ⚡ ☀️ 🌈 ☁️ ❄️ ☔ 🎉 🎊 🎈 🎁 🏆 🥇 🥈 🥉 🏅 ✅ ❌ ❓ ❗ ⚠️ 🚫 ♻️ 🆗 🆕 🔔
        """)),
        Category("🐶", list("""
            🐶 🐱 🐭 🐹 🐰 🦊 🐻 🐼 🐨 🐯 🦁 🐮 🐷 🐸 🐵 🙈 🙉 🙊 🐔 🐧 🐦 🐤 🦆 🦅 🦉 🐺 🐴 🦄 🐝 🦋
            🐌 🐞 🐢 🐍 🐙 🦀 🐠 🐬 🐳 🦈 🐘 🦒 🐪 🐕 🐈 🌵 🌲 🌳 🌴 🌱 🌿 🍀 🍁 🍂 🌷 🌹 🌻 🌼 🌸 💐
        """)),
        Category("🍕", list("""
            🍏 🍎 🍐 🍊 🍋 🍌 🍉 🍇 🍓 🫐 🍒 🍑 🥭 🍍 🥥 🥝 🍅 🥑 🥦 🥕 🌽 🌶️ 🥔 🥐 🥖 🧀 🥚 🍳 🥓 🍔
            🍟 🍕 🌭 🥪 🌮 🌯 🥗 🍝 🍜 🍣 🍱 🍤 🍙 🍚 🍰 🎂 🧁 🍩 🍪 🍫 🍬 🍭 🍦 ☕ 🍵 🧃 🥤 🍺 🍻 🍷
            🥂 🍸 🍹 🍾
        """)),
        Category("⚽", list("""
            ⚽ 🏀 🏈 ⚾ 🎾 🏐 🏉 🎱 🏓 🏸 🥊 🥋 ⛳ 🎣 🎿 🏂 🏋️ 🚴 🏊 🧘 🎮 🕹️ 🎲 🧩 ♟️ 🎯 🎳 🎨 🎬 🎤
            🎧 🎼 🎹 🥁 🎷 🎺 🎸 🎻 🚗 🚕 🚌 🚑 🚒 🚲 🛵 🏍️ ✈️ 🚀 🚁 ⛵ 🚢 🚆 🏠 🏢 🏥 🏫 ⛪ 🏰 🗽 🗼
            🏖️ 🏔️ 🌋 🗺️ 🧭
        """)),
        Category("💡", list("""
            ⌚ 📱 💻 ⌨️ 🖥️ 🖨️ 🖱️ 💾 📷 📸 🎥 📞 ☎️ 📺 📻 ⏰ ⏳ 🔋 🔌 💡 🔦 🕯️ 💸 💵 💶 💳 💎 ⚖️ 🔧 🔨
            ⚙️ 🔒 🔓 🔑 🗝️ 🚪 🛏️ 🛋️ 🚿 🧴 🧹 🧺 🛒 🎒 👓 🕶️ 👔 👕 👖 👗 👟 👠 🧢 💍 ✏️ 📝 📌 📎 📅 📦
            ✉️ 📧 📚 📖 🔍 🔎 🧪 💊 🩺
        """)),
        Category("🏳️", list("""
            🏁 🚩 🏳️ 🏴 🏳️‍🌈 🇮🇹 🇪🇸 🇫🇷 🇩🇪 🇵🇹 🇧🇷 🇬🇧 🇺🇸 🇨🇦 🇲🇽 🇦🇷 🇨🇭 🇦🇹 🇧🇪 🇳🇱 🇵🇱 🇺🇦 🇬🇷 🇮🇪 🇸🇪 🇳🇴 🇩🇰 🇫🇮 🇯🇵 🇨🇳
            🇮🇳 🇦🇺 🇪🇺
        """)),
    )

    /** The last ones used, newest first, this run only. */
    val recent = mutableStateListOf<String>()

    fun used(e: String) {
        recent.remove(e)
        recent.add(0, e)
        while (recent.size > 30) recent.removeAt(recent.lastIndex)
    }
}

/**
 * The panel, above the button that opened it. [onPick] gets each emoji clicked; [closeOnPick]
 * (reactions) closes it after one.
 */
@Composable
fun EmojiPanel(onPick: (String) -> Unit, onClose: () -> Unit, closeOnPick: Boolean = false) {
    Popup(popupPositionProvider = AboveAnchor, onDismissRequest = onClose, properties = PopupProperties(focusable = true)) {
        var tab by remember { mutableStateOf(if (Emoji.recent.isEmpty()) 0 else -1) }
        Column(
            Modifier.width(360.dp).shadow(12.dp, RoundedCornerShape(14.dp)).background(Bar, RoundedCornerShape(14.dp)).padding(8.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                if (Emoji.recent.isNotEmpty()) TabCell(DeskIcons.Reset, tab == -1, t("Usate di recente")) { tab = -1 }
                Emoji.categories.forEachIndexed { i, c -> TabCell(c.tab, tab == i) { tab = i } }
            }
            val items = if (tab == -1) Emoji.recent.toList() else Emoji.categories[tab].items
            LazyVerticalGrid(GridCells.Fixed(8), Modifier.fillMaxWidth().height(260.dp).padding(top = 6.dp)) {
                items(items, key = { it }) { e ->
                    Box(
                        Modifier.size(42.dp).clip(RoundedCornerShape(10.dp)).clickable {
                            Emoji.used(e)
                            onPick(e)
                            if (closeOnPick) onClose()
                        },
                        contentAlignment = Alignment.Center,
                    ) { Text(e, fontSize = 24.sp) }
                }
            }
        }
    }
}

/** Above the button (below it if there's no room), kept inside the window. */
private object AboveAnchor : androidx.compose.ui.window.PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: androidx.compose.ui.unit.IntRect, windowSize: androidx.compose.ui.unit.IntSize,
        layoutDirection: androidx.compose.ui.unit.LayoutDirection, popupContentSize: androidx.compose.ui.unit.IntSize,
    ): IntOffset {
        val x = anchorBounds.left.coerceAtMost(windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val above = anchorBounds.top - popupContentSize.height - 8
        val y = if (above >= 0) above else (anchorBounds.bottom + 8).coerceAtMost(windowSize.height - popupContentSize.height).coerceAtLeast(0)
        return IntOffset(x, y)
    }
}

@Composable
private fun TabCell(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(38.dp).clip(RoundedCornerShape(10.dp)).background(if (selected) SurfaceColor else Color.Transparent).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, fontSize = 20.sp) }
}

@Composable
private fun TabCell(icon: androidx.compose.ui.graphics.vector.ImageVector, selected: Boolean, label: String, onClick: () -> Unit) {
    Box(
        Modifier.size(38.dp).clip(RoundedCornerShape(10.dp)).background(if (selected) SurfaceColor else Color.Transparent).clickable(onClickLabel = label, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Ic(icon, 20.dp, contentDescription = label) }
}
