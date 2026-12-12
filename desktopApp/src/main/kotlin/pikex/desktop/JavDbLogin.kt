package pikex.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import pikex.library.CatalogFailure
import pikex.platform.ProxyMode
import pikex.platform.JavSource
import pikex.platform.validateJavSession

internal data class JavBrowserLogin(val session: String?, val page: String? = null)

internal suspend fun openJavDbLogin(proxy: ProxyMode, site: JavSource, profile: Path? = null): JavBrowserLogin? =
    runJavBrowser(proxy, site, profile)?.let { payload ->
        if (site != JavSource.JAVBUS) JavBrowserLogin(validateJavSession(payload, site))
        else JavBrowserLogin(
            payload.substringBefore('\n').takeIf(String::isNotBlank)?.let { validateJavSession(it, site) },
            payload.substringAfter('\n', ""),
        )
    }

internal suspend fun readJavBusPage(proxy: ProxyMode, profile: Path, code: String): String? {
    val completed = withTimeoutOrNull(30_000) { listOf(runJavBrowser(proxy, JavSource.JAVBUS, profile, code)) }
        ?: throw CatalogFailure("JavBus 网页读取超时，请检查连接")
    return completed.single()
}

private suspend fun runJavBrowser(proxy: ProxyMode, site: JavSource, savedProfile: Path?, code: String? = null): String? =
    withContext(Dispatchers.IO) {
    val executable = sequenceOf(
        System.getProperty("compose.application.resources.dir")?.let { Path.of(it, "javdb-login", "JavDbLogin.exe") },
        System.getProperty("pikex.javLogin.devDir")?.let { Path.of(it, "JavDbLogin.exe") },
    ).filterNotNull().firstOrNull { Files.isRegularFile(it) }
        ?: throw CatalogFailure("找不到网页验证组件，请重新安装 Pikex")
    val profile = savedProfile ?: Files.createTempDirectory("pikex-javdb-login-")
    var process: Process? = null
    try {
        val command = listOf(executable.toString(), profile.toString(), proxy.key, site.name) + listOfNotNull(code)
        val child = ProcessBuilder(command)
            .directory(executable.parent.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        process = child
        child.outputStream.close()
        val limit = if (site == JavSource.JAVBUS) 2_004_099 else 4098
        val output = CompletableFuture.supplyAsync { child.inputStream.use { it.readNBytes(limit + 1) } }
        when (child.onExit().await().exitValue()) {
            0 -> output.await().takeIf { it.size <= limit }?.decodeToString()
                ?: throw CatalogFailure("${site.label} 返回的数据过大")
            1 -> if (code == null) null else throw CatalogFailure("JavBus 网页会话已失效，请在设置中重新验证")
            4 -> null
            2 -> throw CatalogFailure("未找到 Microsoft Edge WebView2 Runtime，请安装 Evergreen Runtime 后重试")
            else -> throw CatalogFailure("无法打开 ${site.label} 网页")
        }
    } finally {
        withContext(NonCancellable) {
            process?.let {
                if (it.isAlive) it.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            }
            if (savedProfile == null) runCatching { removeJavBrowserProfile(profile) }
        }
    }
}

internal fun removeJavBrowserProfile(profile: Path) {
    if (!Files.exists(profile)) return
    Files.walk(profile).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
}
