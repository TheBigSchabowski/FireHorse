plugins {
    kotlin("multiplatform")
    kotlin("plugin.serialization")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
    id("com.android.kotlin.multiplatform.library")
}

kotlin {
    jvmToolchain(21)

    jvm("desktop")

    android {
        namespace = "repertoire.shared"
        compileSdk = 36
        minSdk = 26
        androidResources { enable = true }
    }

    applyDefaultHierarchyTemplate()

    sourceSets {
        // Desktop and Android both run on the JVM: file and date handling lives here once.
        val jvmCommonMain by creating {
            dependsOn(commonMain.get())
            dependencies {
                implementation("com.github.mwiede:jsch:2.28.9")
                implementation("org.bouncycastle:bcprov-jdk18on:1.83")
            }
        }
        named("desktopMain") { dependsOn(jvmCommonMain) }
        named("androidMain") { dependsOn(jvmCommonMain) }

        commonMain.dependencies {
            api("org.jetbrains.compose.runtime:runtime:1.11.1")
            api("org.jetbrains.compose.foundation:foundation:1.11.1")
            api("org.jetbrains.compose.material3:material3:1.9.0")
            implementation("org.jetbrains.compose.components:components-resources:1.11.1")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
        }
        // The Main dispatcher on the desktop (Swing's event thread), for work the app starts in the background;
        // Android brings its own. Same version as the coroutines Compose uses.
        named("desktopMain").dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            // runTest for the engine session; the same version Compose brings along.
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
        }
        // Skia for the tests that feed taps into an off-screen Compose scene, and Apache Mina SSHD for local SSH tests.
        named("desktopTest").dependencies {
            implementation(compose.desktop.currentOs)
            implementation("org.apache.sshd:sshd-core:2.14.0")
            implementation("net.i2p.crypto:eddsa:0.3.0")
            implementation("org.slf4j:slf4j-nop:2.0.16")
        }
    }
}

compose.resources {
    packageOfResClass = "repertoire.shared.resources"
}
