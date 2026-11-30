package hunter

import hunter.app.checkApplicationBytecode
import kotlin.test.Test
import kotlin.test.assertTrue

class ApplicationBytecodeTest {
    @Test
    fun `JVM can load and verify every application class including Compose screens`() {
        assertTrue(checkApplicationBytecode() > 0)
    }
}
