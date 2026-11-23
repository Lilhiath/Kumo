package com.example.tuio.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.tuio.R
import com.example.tuio.data.GroupEvent
import com.example.tuio.ui.chat.TimerDialog
import com.example.tuio.ui.chat.groupEventText
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Test dell'interfaccia (Compose) sui punti delicati: scelta dei messaggi a tempo e testi degli
 * avvisi al posto dei messaggi eliminati. Eseguire con
 * `-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true` per non perdere i dati dell'app.
 */
@RunWith(AndroidJUnit4::class)
class FeatureUiTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun timerDialogOffersShortTimesAndReturnsTheChoice() {
        var picked: Long? = -1L
        compose.setContent { TimerDialog(current = null, onPick = { picked = it }, onDismiss = {}) }
        compose.onNodeWithText(context.getString(R.string.timer_1m)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.timer_5m)).performClick()
        compose.runOnIdle { assertEquals(5 * 60_000L, picked) }
    }

    @Test
    fun timerDialogOffTurnsTimersOff() {
        var picked: Long? = -1L
        compose.setContent { TimerDialog(current = 60_000L, onPick = { picked = it }, onDismiss = {}) }
        compose.onNodeWithText(context.getString(R.string.timer_off)).performClick()
        compose.runOnIdle { assertEquals(null, picked) }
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
