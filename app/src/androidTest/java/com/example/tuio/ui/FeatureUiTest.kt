package com.example.tuio.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.tuio.R
import com.example.tuio.data.GroupEvent
import com.example.tuio.ui.chat.TimedMessageDialog
import com.example.tuio.ui.chat.groupEventText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Test dell'interfaccia (Compose) sui punti delicati: il messaggio a tempo (graffetta) e i testi
 * degli avvisi al posto dei messaggi eliminati. Eseguire con
 * `-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true` per non perdere i dati dell'app.
 */
@RunWith(AndroidJUnit4::class)
class FeatureUiTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun timedMessageSendsTextWithChosenDuration() {
        var sent: Triple<String, android.net.Uri?, Long>? = null
        compose.setContent {
            TimedMessageDialog(
                onSend = { t, items, ms -> sent = Triple(t, null, ms); assertEquals(0, items.size) },
                onDismiss = {},
                loadMedia = { emptyList() },
                thumbnail = { null },
            )
        }
        val send = compose.onNode(
            androidx.compose.ui.test.hasContentDescription(context.getString(R.string.chat_send)),
            useUnmergedTree = true,
        )
        // Vuoto: non si può inviare (niente invio al tocco).
        send.performClick()
        compose.runOnIdle { assertNull(sent) }
        compose.onNode(androidx.compose.ui.test.hasSetTextAction()).performTextInput("segreto")
        // Selettore della durata: parte da 1 ora, si apre la tendina e si sceglie 5 minuti.
        compose.onNodeWithText(context.getString(R.string.timer_1h)).performClick()
        compose.onNodeWithText(context.getString(R.string.timer_1m)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.timer_5m)).performClick()
        send.performClick()
        compose.runOnIdle {
            assertEquals("segreto", sent?.first)
            assertNull(sent?.second)
            assertEquals(5 * 60_000L, sent?.third)
        }
    }

    @Test
    fun deletedNoticesHaveTheirText() {
        assertEquals(context.getString(R.string.gev_deleted_me), groupEventText(context, GroupEvent.encode(GroupEvent.DELETED, null, null)))
        assertEquals(context.getString(R.string.gev_deleted, "Bea"), groupEventText(context, GroupEvent.encode(GroupEvent.DELETED, "Bea", null)))
        assertEquals(
            context.resources.getQuantityString(R.plurals.gev_timer_deleted, 3, 3),
            groupEventText(context, GroupEvent.encode(GroupEvent.TIMER_DELETED, null, "3")),
        )
        assertEquals(context.getString(R.string.gev_secure_twin, "Bea"), groupEventText(context, GroupEvent.encode(GroupEvent.SECURE_TWIN, "Bea", null)))
    }
}
