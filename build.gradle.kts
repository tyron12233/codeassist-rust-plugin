// The Rust plugin: rustc, cargo and rust-analyzer on the device, shipped as its own Android app.
//
// The toolchain is not in this repository: `tools/rust-toolchain/stage.sh` stages it, and this module packages what
// that left behind. Building without it produces an APK that installs and reports that it has no Rust for the device.
import java.util.Properties

plugins {
    // Puts the Kotlin Gradle plugin on the classpath at CodeAssist's Kotlin version; AGP's built-in Kotlin
    // compiles with it. The SPI jars carry that version's metadata, which an older compiler rejects.
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

/** Where `stage.sh` put its output. Override with `-Prust.toolchain.dir=...`. */
val toolchainOut: File = providers.gradleProperty("rust.toolchain.dir").orNull?.let(::File)
    ?: rootProject.file("tools/rust-toolchain/build/out")

android {
    namespace = "dev.codeassist.rust"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.codeassist.rust"
        // The IDE's own floor: this code runs inside the IDE's process.
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }

    // Signed with the IDE's upload key when one is configured (a gitignored keystore.properties at the repo
    // root), as the other plugins are; with none the release variant is left unsigned.
    signingConfigs {
        val keystoreProps = Properties().apply {
            val f = rootProject.file("keystore.properties")
            if (f.exists()) f.inputStream().use { load(it) }
        }
        fun signingValue(key: String, name: String): String? =
            keystoreProps.getProperty(key) ?: (findProperty(name) as String?) ?: System.getenv(name)

        val storeFileResolved = signingValue("storeFile", "RELEASE_STORE_FILE")?.let { rootProject.file(it) }
        if (storeFileResolved != null && storeFileResolved.exists()) {
            create("release") {
                storeFile = storeFileResolved
                storePassword = signingValue("storePassword", "RELEASE_STORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "RELEASE_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        // Never minify a plugin: the IDE loads the entry points by the names in the packaged manifest.
        getByName("debug") { isMinifyEnabled = false }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // One APK per ABI, as flavors rather than ABI splits: the sysroot is an asset of its own for each, which splits
    // would put into every APK.
    flavorDimensions += "abi"
    productFlavors {
        for ((flavor, abi) in listOf("arm64" to "arm64-v8a", "x64" to "x86_64")) {
            create(flavor) {
                dimension = "abi"
                ndk { abiFilters += abi }
            }
            sourceSets.getByName(flavor) {
                jniLibs.srcDir(File(toolchainOut, "$abi/jniLibs"))
                assets.srcDir(File(toolchainOut, "$abi/assets"))
            }
        }
    }

    packaging {
        jniLibs {
            // The compiler has to exist as a FILE to be run: left in the APK it is mapped straight out of the
            // archive, which gives a child process nothing to exec.
            useLegacyPackaging = true
            keepDebugSymbols += "**/*.so"
        }
    }
}

// JUnit 5, like the rest of this build. AGP defaults a unit test task to JUnit 4.
tasks.withType<Test>().configureEach { useJUnitPlatform() }

dependencies {
    // The SPI and the Kotlin, coroutines and Compose versions the IDE provides, as one coordinate.
    compileOnly(platform(libs.codeassist.plugin.bom))
    testImplementation(platform(libs.codeassist.plugin.bom))
    // Compiled against, never bundled: the IDE's classloader is the parent of the plugin's.
    val spi = listOf(
        "plugin-api", "plugin-ui-api", "platform-core", "build-api", "language-api", "lsp-api", "analysis-api",
        "project-model-api", "vfs-api",
    )
    for (module in spi) {
        compileOnly("com.github.tyron12233.CodeAssist:$module")
        testImplementation("com.github.tyron12233.CodeAssist:$module")
    }
    compileOnly(libs.kotlinx.coroutines.core)
    compileOnly(libs.androidx.compose.runtime)
    compileOnly(libs.androidx.compose.foundation)
    compileOnly(libs.androidx.compose.ui)
    compileOnly(libs.androidx.compose.material3)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.kotlinx.coroutines.core)
    // The Compose compiler needs its runtime on every classpath it compiles for.
    testImplementation(libs.androidx.compose.runtime)
    // Android's own org.json is a stub in a unit test.
    testImplementation(libs.org.json)
}

// As CodeAssist compiles its own Kotlin: against the JDK 17 API, which is what ART offers a plugin.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions { freeCompilerArgs.add("-Xjdk-release=17") }
}
