import java.io.File
import org.jetbrains.compose.desktop.application.dsl.AotMode
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractCreateDistributableTask
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    kotlin("plugin.compose")
    id("org.jetbrains.compose")
}

kotlin.compilerOptions.jvmTarget.set(JvmTarget.JVM_21)
java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

dependencies {
    implementation(project(":shared"))
    // Keep the verified Compose and Skiko runtime while using the newer packaging plugin.
    implementation("org.jetbrains.compose.desktop:desktop-jvm-windows-x64:1.12.2")
    implementation("org.jetbrains.compose.material:material:1.12.2")
    implementation("net.java.dev.jna:jna:5.18.1")
    implementation("io.github.vinceglb:filekit-dialogs:0.17.1")
    implementation("org.jetbrains.compose.material3:material3:1.10.0-alpha05")
    implementation("com.github.skydoves:colorpicker-compose:1.3.0")
    implementation("androidx.sqlite:sqlite-bundled:2.7.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.2")
    implementation("org.openani.mediamp:mediamp-mpv:0.5.3")
    runtimeOnly("org.openani.mediamp:mediamp-mpv-runtime-windows-x64:0.5.3")
    testImplementation(kotlin("test-junit"))
    testImplementation("org.jetbrains.compose.ui:ui-test-junit4:1.12.2")
}

tasks.test {
    val sample = providers.environmentVariable("PIKEX_SMOKE_SAMPLE")
    inputs.property("smokeSample", sample.orElse(""))
    inputs.property("interactiveDrag", providers.environmentVariable("PIKEX_UI_DRAG_SMOKE").orElse("false"))
    doFirst { sample.orNull?.let { systemProperty("pikex.smoke.sample", it) } }
}

val playerSourceArchive = tasks.register<Zip>("playerSourceArchive") {
    archiveFileName.set("Pikex-source.zip")
    destinationDirectory.set(layout.buildDirectory.dir("source"))
    from(rootProject.layout.projectDirectory) {
        include("desktopApp/src/**", "shared/src/**", "desktopApp/build.gradle.kts", "shared/build.gradle.kts",
            "desktopApp/packaging/**", "build.gradle.kts", "settings.gradle.kts", "gradle.properties",
            "gradle/**", "gradlew", "gradlew.bat", "README.md", "LICENSE", "AGENTS.md")
    }
}
val onWindows = System.getProperty("os.name").startsWith("Windows")
val webViewSdk = rootProject.layout.projectDirectory.dir(".tool/webview2/1.0.3351.48")
val webViewCore = webViewSdk.file("lib/net462/Microsoft.Web.WebView2.Core.dll")
val webViewForms = webViewSdk.file("lib/net462/Microsoft.Web.WebView2.WinForms.dll")
val webViewLoader = webViewSdk.file("runtimes/win-x64/native/WebView2Loader.dll")
val javLoginSource = layout.projectDirectory.file("src/main/windows/JavDbLogin.cs")
val javLoginExe = layout.buildDirectory.file("jav-login/JavDbLogin.exe")
val compileJavLogin = tasks.register<Exec>("compileJavLogin") {
    inputs.files(javLoginSource, webViewCore, webViewForms)
    outputs.file(javLoginExe)
    doFirst {
        val output = javLoginExe.get().asFile
        output.parentFile.mkdirs()
        val compiler = File(System.getenv("SystemRoot"), "Microsoft.NET/Framework64/v4.0.30319/csc.exe")
        commandLine(compiler, "/nologo", "/target:winexe", "/platform:x64", "/optimize+", "/codepage:65001",
            "/out:$output", "/reference:System.Windows.Forms.dll", "/reference:System.Drawing.dll",
            "/reference:${webViewCore.asFile}", "/reference:${webViewForms.asFile}", javLoginSource.asFile)
    }
}

val bundledResources = tasks.register<Sync>("bundledResources") {
    from(layout.projectDirectory.dir("packaging"))
    from(playerSourceArchive) { into("common") }
    if (onWindows) {
        dependsOn(compileJavLogin)
        from(files(javLoginExe, webViewCore, webViewForms, webViewLoader,
            webViewSdk.file("LICENSE.txt"), webViewSdk.file("NOTICE.txt"))) { into("windows/javdb-login") }
    }
    into(layout.buildDirectory.dir("bundled-resources"))
}
tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(bundledResources) }
tasks.withType<JavaExec>().matching { it.name == "run" }.configureEach {
    if (onWindows) {
        dependsOn(bundledResources)
        systemProperty("pikex.javLogin.devDir", layout.buildDirectory.dir("bundled-resources/windows/javdb-login").get().asFile.absolutePath)
    }
}

compose.desktop {
    application {
        mainClass = "pikex.desktop.MainKt"
        jvmArgs += "--enable-native-access=ALL-UNNAMED"
        jvmArgs += "-Djava.net.useSystemProxies=true"
        if (onWindows) {
            // Keep the archive portable across x64 processors with different instruction sets.
            if (JavaVersion.current().isCompatibleWith(JavaVersion.VERSION_25)) {
                jvmArgs += listOf("-XX:+UnlockDiagnosticVMOptions", "-XX:-AOTAdapterCaching", "-XX:-AOTStubCaching")
            }
            buildTypes.release.proguard.isEnabled.set(false)
            buildTypes.release.aot { mode = AotMode.AotPrebuild }
        }
        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Exe)
            packageName = "Pikex"
            packageVersion = "1.0.0"
            outputBaseDir.set(rootProject.layout.projectDirectory.dir("dist"))
            appResourcesRootDir.set(layout.buildDirectory.dir("bundled-resources"))
            includeAllModules = true
            windows {
                iconFile.set(layout.projectDirectory.file("packaging/pikex.ico"))
                menuGroup = "Pikex"
                shortcut = true
                upgradeUuid = "a4162d46-ea64-4886-9fce-0bcbd05a5df2"
            }
        }
    }
}

val mergedDesktopJar = tasks.register<Jar>("mergedDesktopJar") {
    archiveFileName.set("desktopApp-desktop.jar")
    destinationDirectory.set(layout.buildDirectory.dir("release-jar"))
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest.attributes("Multi-Release" to "true")
    from(sourceSets.main.get().output)
    val runtime = configurations.runtimeClasspath.get()
    inputs.files(runtime)
    from({ runtime.files.map { zipTree(it) } }) {
        exclude("META-INF/MANIFEST.MF", "module-info.class", "META-INF/versions/**/module-info.class",
            "META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA", "META-INF/*.EC", "META-INF/INDEX.LIST")
    }
}

if (onWindows) afterEvaluate {
    val releaseImage = tasks.named<AbstractCreateDistributableTask>("createReleaseDistributable")
    val outputBase = compose.desktop.application.nativeDistributions.outputBaseDir
    tasks.named<AbstractJPackageTask>("createReleaseDistributableImpl") {
        destinationDir.set(outputBase.dir("main/app"))
        files.setFrom(mergedDesktopJar.flatMap { it.archiveFile })
        launcherMainJar.set(mergedDesktopJar.flatMap { it.archiveFile })
        mangleJarFilesNames.set(false)
        packageFromUberJar.set(true)
    }
    // Preserve the runnable image path and the existing build command.
    tasks.named<AbstractCreateDistributableTask>("createDistributable") {
        setDependsOn(listOf(releaseImage))
        destinationDir.set(releaseImage.flatMap { it.destinationDir })
    }
}
