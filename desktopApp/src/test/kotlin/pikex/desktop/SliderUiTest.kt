package pikex.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Rule
import kotlin.math.abs
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class SliderUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun roundThumbAlignsWithHorizontalTrack() {
        ui.setContent { PikexTheme(Color(0xFFFF8B57)) {
            Column {
                RoundSlider(.5f, {}, Modifier.width(200.dp).testTag("horizontal"), color = Color.White)
                RoundSlider(.5f, {}, Modifier.width(200.dp).testTag("small"), color = Color.White, smallThumb = true)
            }
        } }
        val horizontal = ui.onNodeWithTag("horizontal").captureToImage().toPixelMap()
        fun horizontalCenter(x: Int): Float {
            val filled = (0 until horizontal.height).filter { y -> horizontal[x, y].red > .95f }
            assertTrue(filled.isNotEmpty())
            return (filled.first() + filled.last()) / 2f
        }
        assertTrue(abs(horizontalCenter(horizontal.width / 4) - horizontalCenter(horizontal.width / 2)) < 1.5f)
        val small = ui.onNodeWithTag("small").captureToImage().toPixelMap()
        val preview = java.nio.file.Path.of(System.getProperty("java.io.tmpdir")).resolve("ui-preview")
        java.nio.file.Files.createDirectories(preview)
        javax.imageio.ImageIO.write(ui.onNodeWithTag("small").captureToImage().toAwtImage(), "png", preview.resolve("slider-small.png").toFile())
        fun thumbX(pixels: androidx.compose.ui.graphics.PixelMap) = (0 until pixels.width).maxBy { x -> (0 until pixels.height).count { y -> pixels[x, y].red > .95f } }
        fun diameter(pixels: androidx.compose.ui.graphics.PixelMap) = (0 until pixels.height).count { y -> pixels[thumbX(pixels), y].red > .95f }
        assertTrue(abs(diameter(small) * 2 - diameter(horizontal)) <= 2, "small=${diameter(small)}, normal=${diameter(horizontal)}")
        val smallTrack = (0 until small.height).filter { y -> small[small.width / 4, y].red > .95f }
        val smallThumb = (0 until small.height).filter { y -> small[thumbX(small), y].red > .95f }
        assertTrue(abs((smallTrack.first() + smallTrack.last()) - (smallThumb.first() + smallThumb.last())) <= 2)
    }
}
