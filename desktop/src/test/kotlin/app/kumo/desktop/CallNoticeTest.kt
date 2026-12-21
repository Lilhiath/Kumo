package app.kumo.desktop

import org.junit.Assert.assertEquals
import org.junit.Test

/** The incoming call's notification names the caller only while Kumo is open for the user. */
class CallNoticeTest {
    @Test fun nameOnlyWhenUnlocked() {
        assertEquals(t("Chiamata da {0}", "Anna"), callNoticeText("Anna", locked = false, hidden = false, hiddenShown = false))
        assertEquals(t("Chiamata in arrivo"), callNoticeText("Anna", locked = true, hidden = false, hiddenShown = false))
    }

    @Test fun hiddenChatNamedOnlyWhileShown() {
        assertEquals(t("Chiamata in arrivo"), callNoticeText("Anna", locked = false, hidden = true, hiddenShown = false))
        assertEquals(t("Chiamata da {0}", "Anna"), callNoticeText("Anna", locked = false, hidden = true, hiddenShown = true))
        assertEquals(t("Chiamata in arrivo"), callNoticeText("Anna", locked = true, hidden = true, hiddenShown = true))
    }
}
