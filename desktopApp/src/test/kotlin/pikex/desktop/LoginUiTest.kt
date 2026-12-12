package pikex.desktop

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Rule
import kotlin.test.*
import pikex.platform.GoogleLoginChallenge

@OptIn(ExperimentalTestApi::class)
class LoginUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun passwordFormSubmitsDirectlyAndCancelClearsPassword() {
        var busy by mutableStateOf(false)
        var submitted: Pair<String, String>? = null
        var cancelled = false
        ui.setContent {
            PikexTheme(Color(0xFFFF8B57)) {
                Column { PasswordLoginForm(busy, null, { account, password -> submitted = account to password; busy = true }, { cancelled = true; busy = false }) }
            }
        }
        ui.onNodeWithText("登录").assertIsNotEnabled()
        ui.onNodeWithText("尚未连接").assertDoesNotExist()
        ui.onNodeWithText("PikPak 已连接").assertDoesNotExist()
        ui.onNodeWithText("邮箱或用户名").performTextInput(" fixture@example.com ")
        ui.onNodeWithText("密码").performTextInput(" synthetic-password ")
        ui.onNodeWithText("密码").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        ui.onNodeWithContentDescription("显示密码").performClick()
        ui.onNodeWithContentDescription("隐藏密码").assertIsDisplayed()
        ui.onNodeWithText("密码").performImeAction()
        assertEquals("fixture@example.com" to " synthetic-password ", submitted)
        ui.onNodeWithContentDescription("显示密码").assertIsNotEnabled()
        ui.onNodeWithText("邮箱或用户名").assertIsNotEnabled()
        ui.onNodeWithText("取消登录").performClick()
        assertTrue(cancelled)
        ui.onNodeWithText("登录").assertIsNotEnabled()
        ui.onNodeWithText("在浏览器中授权").assertDoesNotExist()
    }

    @Test fun googleConfirmationSupportsReopenCopyAndCancel() {
        var opens = 0
        var copied = false
        var cancelled = false
        var error by mutableStateOf<String?>(null)
        val challenge = GoogleLoginChallenge("FIXT-0001", "https://mypikpak.com/auth?fixture=1")
        ui.setContent {
            PikexTheme(Color(0xFFFF8B57)) {
                Column { GoogleConfirmation(challenge, error, { opens++ }, { copied = true }, { cancelled = true }) }
            }
        }
        ui.onNodeWithText("FIXT-0001").assertIsDisplayed()
        ui.onNodeWithText("重新打开浏览器").performClick()
        assertEquals(1, opens)
        ui.onNodeWithText("复制登录链接").performClick()
        assertTrue(copied)
        ui.onNodeWithText("已复制登录链接").assertIsDisplayed()
        ui.runOnIdle { error = "未能打开默认浏览器，请复制登录链接或重新打开" }
        ui.onNodeWithText("未能打开默认浏览器，请复制登录链接或重新打开").assertIsDisplayed()
        ui.onNodeWithText("取消等待并返回").performClick()
        assertTrue(cancelled)
    }

    @Test fun phoneFormValidatesAndUsesInternationalNumber() {
        var submitted: Pair<String, String>? = null
        var showing by mutableStateOf(true)
        ui.setContent {
            PikexTheme(Color(0xFFFF8B57)) {
                Column {
                    if (showing) PasswordLoginForm(false, null, { account, password -> submitted = account to password }, {})
                    else Text("其他页面")
                }
            }
        }
        ui.onNodeWithText("手机号").performClick()
        ui.onNodeWithText("区号").performTextReplacement("1")
        ui.onNodeWithText("手机号码").performTextInput("abc")
        ui.onNodeWithText("密码").performTextInput("synthetic-password")
        ui.onNodeWithText("登录").performClick()
        assertNull(submitted)
        ui.onNodeWithText("请输入有效的手机号，国际号码需包含国家或地区区号").assertIsDisplayed()
        ui.onNodeWithText("手机号码").performTextReplacement("202 555-0123")
        ui.onNodeWithText("登录").performClick()
        assertEquals("+12025550123" to "synthetic-password", submitted)
        ui.runOnIdle { showing = false }
        ui.runOnIdle { showing = true }
        ui.onNodeWithText("登录").assertIsNotEnabled()
        ui.onNodeWithText("邮箱或用户名").assertIsDisplayed()
    }
}
