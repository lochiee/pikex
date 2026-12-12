plugins {
    kotlin("multiplatform") version "2.4.21" apply false
    kotlin("jvm") version "2.4.21" apply false
    kotlin("plugin.serialization") version "2.4.21" apply false
    kotlin("plugin.compose") version "2.4.21" apply false
    id("org.jetbrains.compose") version "1.13.0-rc01" apply false
}

layout.buildDirectory.set(layout.projectDirectory.dir(".temp/build/root"))

subprojects {
    layout.buildDirectory.set(rootProject.layout.projectDirectory.dir(".temp/build/$name"))
    tasks.withType<Test>().configureEach {
        val temporary = layout.buildDirectory.dir("test-tmp")
        doFirst {
            val directory = temporary.get().asFile
            directory.mkdirs()
            systemProperty("java.io.tmpdir", directory.absolutePath)
        }
        jvmArgs("--enable-native-access=ALL-UNNAMED")
    }
}
