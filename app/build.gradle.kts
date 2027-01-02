import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// --- Build-time configuration ------------------------------------------------
// Values come from (in order): environment variables, Gradle properties
// (-P or ~/.gradle/gradle.properties), then android/freedom-build.properties.
// Never commit freedom-build.properties with real secrets.
val localConfig = Properties().apply {
    val f = rootProject.file("freedom-build.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}

fun cfg(key: String, env: String): String =
    (System.getenv(env)
        ?: (findProperty(key) as String?)
        ?: localConfig.getProperty(key)
        ?: "").trim()

val freedomMainUrl = cfg("freedom.mainUrl", "FREEDOM_MAIN_URL").trimEnd('/')
val freedomTunnelSecret = cfg("freedom.tunnelSecret", "FREEDOM_TUNNEL_SECRET")
val freedomGithubConfigUrl = cfg("freedom.githubConfigUrl", "FREEDOM_GITHUB_CONFIG_URL")
    .ifBlank { "https://sahadat01832-del.github.io/freedom-smp-config/nodes.json" }
val freedomHandshakeSecret = cfg("freedom.handshakeSecret", "FREEDOM_HANDSHAKE_SECRET")
val freedomLegacyHandshakeSecret = cfg("freedom.legacyHandshakeSecret", "FREEDOM_LEGACY_HANDSHAKE_SECRET")
    .ifBlank { "fsmp-v1-handshake-key-2026-official" }

val requestedTasks = gradle.startParameter.taskNames.joinToString(" ")
val buildingNode = requestedTasks.contains("Node", ignoreCase = true)
val buildingHub = requestedTasks.contains("Hub", ignoreCase = true)

if (buildingNode || buildingHub) {
    val problems = mutableListOf<String>()
    if (freedomTunnelSecret.length < 32) {
        problems += "freedom.tunnelSecret is missing or shorter than 32 characters"
    }
    if (buildingNode) {
        if (freedomMainUrl.isBlank() || !(freedomMainUrl.startsWith("http://") || freedomMainUrl.startsWith("https://"))) {
            problems += "freedom.mainUrl must be an http:// or https:// base URL for node builds"
        }
        if (freedomGithubConfigUrl.isBlank() || !freedomGithubConfigUrl.startsWith("https://")) {
            problems += "freedom.githubConfigUrl must be an https:// URL"
        }
    }
    if (problems.isNotEmpty()) {
        throw GradleException(
            "Freedom build configuration is incomplete:\n  - " + problems.joinToString("\n  - ") +
                "\nSet these keys in PumpkinPocket/android/freedom-build.properties " +
                "(see freedom-build.properties.example) or pass -Pfreedom.<key>=<value>."
        )
    }
}

val keystoreFilePath = System.getenv("FREEDOM_KEYSTORE_PATH").orEmpty()
val releaseKeystoreFile = File(keystoreFilePath)
val hasReleaseKeystore = keystoreFilePath.isNotBlank() && releaseKeystoreFile.isFile

android {
    namespace = "org.pumpkinpocket"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.pumpkinpocket"
        minSdk = 26
        targetSdk = 35
        versionCode = 14
        versionName = "0.4.6"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    flavorDimensions += listOf("role", "abi")
    productFlavors {
        create("hub") {
            dimension = "role"
            applicationId = "org.pumpkinpocket.hub"
            buildConfigField("String", "ROLE", "\"hub\"")
            buildConfigField("String", "MAIN_URL", "\"\"")
            buildConfigField("String", "GITHUB_CONFIG_URL", "\"$freedomGithubConfigUrl\"")
            buildConfigField("String", "TUNNEL_SECRET", "\"$freedomTunnelSecret\"")
            buildConfigField("String", "HANDSHAKE_SECRET", "\"$freedomHandshakeSecret\"")
            buildConfigField("String", "LEGACY_HANDSHAKE_SECRET", "\"$freedomLegacyHandshakeSecret\"")
        }
        create("node") {
            dimension = "role"
            applicationId = "org.pumpkinpocket.node"
            buildConfigField("String", "ROLE", "\"node\"")
            buildConfigField("String", "MAIN_URL", "\"$freedomMainUrl\"")
            buildConfigField("String", "GITHUB_CONFIG_URL", "\"$freedomGithubConfigUrl\"")
            buildConfigField("String", "TUNNEL_SECRET", "\"$freedomTunnelSecret\"")
            // Node never runs the launcher security hub, so no handshake secrets ship in it.
            buildConfigField("String", "HANDSHAKE_SECRET", "\"\"")
            buildConfigField("String", "LEGACY_HANDSHAKE_SECRET", "\"\"")
        }
        create("arm64") {
            dimension = "abi"
            ndk {
                abiFilters += listOf("arm64-v8a")
            }
        }
        create("armv7") {
            dimension = "abi"
            versionNameSuffix = "-armv7"
            ndk {
                abiFilters += listOf("armeabi-v7a")
            }
        }
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = System.getenv("FREEDOM_KEYSTORE_PASSWORD").orEmpty()
                keyAlias = System.getenv("FREEDOM_KEY_ALIAS").orEmpty().ifBlank { "freedom" }
                keyPassword = System.getenv("FREEDOM_KEY_PASSWORD").orEmpty()
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            // Stable release key (from GitHub secrets via FREEDOM_KEYSTORE_PATH) so APKs update in place.
            // Local builds without a keystore fall back to the debug key.
            signingConfig = if (hasReleaseKeystore) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            // Required so libpumpkin.so and libplayit.so are extracted and executable on Android 10+ (W^X).
            useLegacyPackaging = true
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

val expectedNativeAbis = listOf("arm64-v8a", "armeabi-v7a")
val expectedElfMachines = mapOf("arm64-v8a" to 183, "armeabi-v7a" to 40) // EM_AARCH64, EM_ARM
val jniRootFile = file("src/main/jniLibs")

fun readElfMachine(file: File): Int {
    val header = ByteArray(20)
    val read = file.inputStream().use { input -> input.read(header) }
    if (read != header.size) return -1
    if (header[0] != 0x7f.toByte() || header[1] != 'E'.code.toByte() ||
        header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte()
    ) return -1
    return (header[18].toInt() and 0xff) or ((header[19].toInt() and 0xff) shl 8)
}

val verifyNativeEngines = tasks.register("verifyNativeEngines") {
    group = "verification"
    description = "Fails when libpumpkin.so is missing or built for the wrong ABI."
    doLast {
        val problems = mutableListOf<String>()
        expectedNativeAbis.forEach { abi ->
            val engine = File(jniRootFile, "$abi/libpumpkin.so")
            val relative = engine.absolutePath
            when {
                !engine.isFile -> problems += "missing $relative"
                engine.length() == 0L -> problems += "empty $relative"
                readElfMachine(engine) != expectedElfMachines[abi] ->
                    problems += "invalid ELF for $abi: $relative"
            }
        }
        if (problems.isNotEmpty()) {
            throw GradleException(
                "Pumpkin engine binary is not ready for packaging:\n  - " +
                    problems.joinToString("\n  - ") +
                    "\nBuild it first with: scripts/build-android-rust.sh (set ANDROID_NDK_HOME and PUMPKIN_REPO)"
            )
        }
    }
}

tasks.named("preBuild") {
    dependsOn(verifyNativeEngines)
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.02")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.github.luben:zstd-jni:1.5.6-9@aar")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
