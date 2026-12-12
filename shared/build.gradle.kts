import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
}

kotlin {
    jvm {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_21)
    }
    sourceSets {
        commonMain.dependencies {
            api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
            implementation("androidx.sqlite:sqlite:2.7.1")
        }
        jvmMain.dependencies {
            implementation("androidx.sqlite:sqlite-bundled:2.7.1")
            implementation("io.github.nihildigit:pikpak-kotlin:3.2.0") {
                exclude(group = "org.slf4j", module = "slf4j-simple")
            }
            implementation("io.ktor:ktor-client-okhttp:3.4.2")
            implementation("net.java.dev.jna:jna-platform:5.18.1")
            runtimeOnly("org.slf4j:slf4j-nop:2.0.17")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
        }
        jvmTest.dependencies {
            implementation("io.ktor:ktor-client-mock:3.4.2")
        }
    }
}
