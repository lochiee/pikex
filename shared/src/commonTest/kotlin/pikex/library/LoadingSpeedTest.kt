package pikex.library

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import pikex.playback.LoadingSpeed

class LoadingSpeedTest {
    @Test
    fun loadingUsesFreshCdnBytesAndSuppressesShortMetadataProbes() {
        val clock = TestTimeSource()
        val speed = LoadingSpeed(clock)
        assertNull(speed.sample(null))
        assertNull(speed.sample(0))
        clock += 350.milliseconds
        assertNull(speed.sample(32_768))
        clock += 500.milliseconds
        assertEquals("1.0 MB/s", speed.sample(32_768 + 524_288))
        assertNull(speed.sample(null))
        assertNull(speed.sample(12))
        clock += 1500.milliseconds
        assertEquals("0 KB/s", speed.sample(12))
    }
}
