import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import app.kumo.desktop.LinkedMessageActions
import app.kumo.desktop.link.LinkedChats
import app.kumo.desktop.link.MsgItem
import com.example.tuio.link.LinkProtocol
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** The linked chat's message actions, driven with a mouse offscreen, as laid out in the chat. */
@OptIn(ExperimentalTestApi::class)
class LinkedUiTest {
    // The items are found by their Italian text: on a computer in another language (the Linux
    // build runs in English) they would be translated.
    @Before fun italian() = app.kumo.desktop.Lang.set("it")

    @After fun systemLanguage() = app.kumo.desktop.Lang.set(null)

    @Test
    fun `a quick reaction under the mouse goes to the phone`() = runComposeUiTest {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val chats = LinkedChats().apply { sendFrame = { sent += it; true } }
        chats.open(9)
        val m = MsgItem(id = 5, outgoing = false, kind = LinkProtocol.K_TEXT, text = "ciao", at = 0, state = "RECEIVED", sender = null, edited = false)
        setContent {
            SelectionContainer {
                LazyColumn {
                    item {
                        val hover = remember { MutableInteractionSource() }
                        val hovered by hover.collectIsHoveredAsState()
                        Row(Modifier.fillMaxWidth().hoverable(hover)) {
                            Text(m.text)
                            LinkedMessageActions(m, chats, visible = hovered, canAct = true, onReply = {}, onEdit = {})
                        }
                    }
                }
            }
        }
        val emoji = app.kumo.desktop.peer.PeerWire.QUICK_REACTIONS.first()
        // As a person does: the mouse reaches the message first, then clicks the reaction.
        onNodeWithText("ciao").performMouseInput { moveTo(center) }
        waitForIdle()
        onNodeWithText(emoji).performMouseInput { click() }
        waitForIdle()
        val react = sent.lastOrNull { it["t"] == LinkProtocol.T_MSG_ACT }
        assertEquals(mapOf("t" to LinkProtocol.T_MSG_ACT, "chat" to "9", "id" to "5", "a" to LinkProtocol.A_REACT, "emoji" to emoji), react)
    }

    @Test
    fun `the more menu stars, pins and forwards (phone 1_20_6)`() = runComposeUiTest {
        val sent = CopyOnWriteArrayList<Map<String, String>>()
        val chats = LinkedChats().apply { sendFrame = { sent += it; true } }
        chats.open(9)
        val m = MsgItem(id = 5, outgoing = true, kind = LinkProtocol.K_TEXT, text = "ciao", at = 0, state = "READ", sender = null, edited = false, forwardable = true)
        var forwarded: MsgItem? = null
        var info: MsgItem? = null
        setContent {
            Row {
                LinkedMessageActions(
                    m, chats, visible = true, canAct = true, onReply = {}, onEdit = {},
                    extra = true, onForward = { forwarded = it }, onInfo = { info = it },
                )
            }
        }
        fun menu(item: String) {
            onNodeWithContentDescription("Altre azioni").performMouseInput { click() }
            waitForIdle()
            onNodeWithText(item).performMouseInput { click() }
            waitForIdle()
        }
        menu("Segna come importante")
        assertEquals(LinkProtocol.A_STAR, sent.last()["a"])
        menu("Fissa in alto")
        assertEquals(LinkProtocol.A_PIN_MSG, sent.last()["a"])
        menu("Inoltra…")
        assertEquals(5L, forwarded?.id)
        menu("Info messaggio")
        assertEquals(5L, info?.id)
    }

    @Test
    fun `an older phone shows none of the new items`() = runComposeUiTest {
        val chats = LinkedChats().apply { sendFrame = { true } }
        chats.open(9)
        val m = MsgItem(id = 5, outgoing = true, kind = LinkProtocol.K_TEXT, text = "ciao", at = 0, state = "READ", sender = null, edited = false, forwardable = true)
        setContent { Row { LinkedMessageActions(m, chats, visible = true, canAct = true, onReply = {}, onEdit = {}) } }
        onNodeWithContentDescription("Altre azioni").performMouseInput { click() }
        waitForIdle()
        onNodeWithText("Elimina per me").assertExists()
        onNodeWithText("Inoltra…").assertDoesNotExist()
        onNodeWithText("Segna come importante").assertDoesNotExist()
    }
}
