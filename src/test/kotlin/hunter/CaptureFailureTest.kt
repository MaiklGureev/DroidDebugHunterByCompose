package hunter

import hunter.core.I18n
import hunter.core.UiLanguage
import hunter.features.traffic.captureFailure
import kotlin.test.*

class CaptureFailureTest {
    @Test
    fun `unsupported Frida spawn gives attach workaround without hiding original failure`() {
        val previous = I18n.language
        try {
            I18n.use(UiLanguage.English)
            val raw = "unable to locate android.os.Process.setArgV0() slot; please file a bug"
            val message = captureFailure(raw)
            assertContains(message, "Open the app manually")
            assertContains(message, "early startup requests will be missed")
            assertContains(message, raw)
            assertEquals("unrelated failure", captureFailure("unrelated failure"))
        } finally { I18n.use(previous) }
    }
}
