package pikex.desktop

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import pikex.library.CatalogFailure
import pikex.library.normalizeLoginAccount
import pikex.platform.GoogleLoginChallenge

@Composable
internal fun AccountPage(app: DesktopState) {
    var changing by remember { mutableStateOf(false) }
    LaunchedEffect(app.connected, app.account, app.authBusy, app.authStatus) {
        if (app.connected && !app.authBusy && app.authStatus == "PikPak 已连接") changing = false
    }
    val enabled = !app.authBusy && !app.scanning
    val clipboard = LocalClipboardManager.current
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 10.dp, end = 32.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(22.dp)) {
        Heading("PikPak账户")
        if (app.connected && !changing) Section("账户与会话") {
            app.authError?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            if (app.authBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { changing = true }, enabled = enabled, shape = controlShape) { Text("重新登录 / 切换账号") }
                ActionOutlinedButton(onClick = app::logout, enabled = enabled, shape = controlShape) { Text("退出账号") }
            }
        } else {
            Section(if (changing) "登录其他账户" else "登录 PikPak") {
                val challenge = app.googleLogin
                if (challenge != null) GoogleConfirmation(challenge, app.authError, app::reopenGoogleLogin,
                    { clipboard.setText(AnnotatedString(challenge.loginUrl)) }, app::cancelLogin)
                else {
                    PasswordLoginForm(app.authBusy, app.authError, app::login, app::cancelLogin, enabled = !app.scanning)
                    ActionOutlinedButton(onClick = app::loginGoogle, enabled = enabled, shape = controlShape) { Text("使用 Google 继续") }
                    Text("密码仅保留在本地", style = MaterialTheme.typography.bodySmall)
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (app.account != null && !app.connected) ActionOutlinedButton(onClick = app::restore, enabled = enabled, shape = controlShape) { Text("恢复会话") }
                if (changing) ActionTextButton(onClick = { changing = false }, enabled = enabled, shape = controlShape) { Text("返回当前账户") }
                if (app.account != null) ActionTextButton(onClick = app::logout, enabled = enabled, shape = controlShape) { Text("退出账号") }
            }
        }
    }
}

@Composable
internal fun PasswordLoginForm(busy: Boolean, error: String?, login: (String, String) -> Unit, cancel: () -> Unit, enabled: Boolean = true) {
    var phone by remember { mutableStateOf(false) }
    var account by remember { mutableStateOf("") }
    var country by remember { mutableStateOf("86") }
    val password = remember { TextFieldState() }
    var visible by remember { mutableStateOf(false) }
    var validation by remember { mutableStateOf<String?>(null) }
    val passwordFocus = remember { FocusRequester() }
    val focus = LocalFocusManager.current
    val editable = enabled && !busy
    DisposableEffect(password) { onDispose { password.edit { replace(0, length, "") } } }
    fun submit() {
        if (!editable || password.text.isEmpty()) return
        val username = try { normalizeLoginAccount(account, if (phone) country else null) }
        catch (error: CatalogFailure) { validation = error.reason; return }
        validation = null
        visible = false
        focus.clearFocus()
        login(username, password.text.toString())
    }
    Column(Modifier.widthIn(max = 480.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(false to "邮箱 / 用户名", true to "手机号").forEach { (mode, label) ->
                FilterChip(selected = phone == mode, enabled = editable, onClick = { phone = mode; account = ""; validation = null },
                    shape = controlShape,
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = .14f)),
                    label = { Text(label) })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
            if (phone) OutlinedTextField(country, { country = it; validation = null }, Modifier.width(100.dp),
                shape = controlShape,
                label = { Text("区号") }, prefix = { Text("+") }, singleLine = true, enabled = editable,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone))
            OutlinedTextField(account, { account = it; validation = null }, Modifier.weight(1f),
                shape = controlShape,
                label = { Text(if (phone) "手机号码" else "邮箱或用户名") }, singleLine = true, enabled = editable,
                isError = validation != null,
                keyboardOptions = KeyboardOptions(keyboardType = if (phone) KeyboardType.Phone else KeyboardType.Email, imeAction = ImeAction.Next),
                keyboardActions = KeyboardActions(onNext = { passwordFocus.requestFocus() }))
        }
        OutlinedSecureTextField(state = password, modifier = Modifier.fillMaxWidth().focusRequester(passwordFocus),
            shape = controlShape,
            label = { Text("密码") }, enabled = editable,
            textObfuscationMode = if (visible) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
            trailingIcon = { IconButton(onClick = { visible = !visible }, enabled = editable) {
                AppIcon(if (visible) "eye-off" else "eye", if (visible) "隐藏密码" else "显示密码")
            } }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), onKeyboardAction = { submit() })
        (validation ?: error)?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall) }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = ::submit, enabled = editable && account.isNotBlank() && password.text.isNotEmpty(), shape = controlShape) {
                Text(if (busy) "正在登录" else "登录")
            }
            if (busy) ActionTextButton(onClick = { password.edit { replace(0, length, "") }; visible = false; cancel() }, shape = controlShape) { Text("取消登录") }
        }
    }
}

@Composable
internal fun GoogleConfirmation(challenge: GoogleLoginChallenge, error: String?, reopen: () -> Unit, copyLink: () -> Unit, cancel: () -> Unit) {
    var copied by remember(challenge) { mutableStateOf(false) }
    Column(Modifier.widthIn(max = 480.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("等待 Google 登录确认", style = MaterialTheme.typography.titleMedium)
        Text(challenge.userCode, style = MaterialTheme.typography.headlineSmall)
        LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = reopen, shape = controlShape) { Text("重新打开浏览器") }
            ActionOutlinedButton(onClick = { copyLink(); copied = true }, shape = controlShape) { Text(if (copied) "已复制登录链接" else "复制登录链接") }
            ActionTextButton(onClick = cancel, shape = controlShape) { Text("取消等待并返回") }
        }
    }
}
