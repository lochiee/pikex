package pikex.desktop

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import org.junit.Assume.assumeTrue
import pikex.platform.ProtectedValue

class WindowsSmokeTest {
    @Test
    fun registersSystemMediaSessionForDesktopWindow() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows") && !java.awt.GraphicsEnvironment.isHeadless())
        java.awt.EventQueue.invokeAndWait {
            val frame = java.awt.Frame()
            try {
                frame.addNotify()
                assertNotNull(WindowsMediaSession.open(frame) {}).use {
                    it.update(playing = true, previous = false, next = true)
                }
            } finally { frame.dispose() }
        }
    }
    @Test
    fun dpapiRoundTrip() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val file = Files.createTempFile("pikex-secret", ".dpapi")
        try {
            val secret = ProtectedValue(file)
            val fixture = "synthetic-pikex-凭据"
            secret.write(fixture)
            assertFalse(Files.readAllBytes(file).decodeToString().contains(fixture))
            assertEquals(fixture, secret.read())
            secret.write(null)
            assertNull(secret.read())
        } finally {
            Files.deleteIfExists(file)
        }
    }

}
