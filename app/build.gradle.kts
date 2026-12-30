import com.android.build.api.variant.impl.VariantOutputImpl
import java.util.Properties

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) load(file.inputStream())
}

fun signingProperty(key: String): String? = localProperties.getProperty(key) ?: System.getenv(key)

// A test build of a commit says so: -PtestBuild=<short commit> gives "0.1.4-beta-test-<commit>",
// shown in Settings and in the APK's file name, so it is never taken for the release.
val appVersionName = "0.1.5-beta" + (findProperty("testBuild")?.let { "-test-$it" } ?: "")

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.detekt)
}

android {
    namespace = "com.github.jvsena42.mandacaru"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.github.kkdao.btcoffgrid"
        minSdk = 29
        targetSdk = 36
        versionCode = 47
        versionName = appVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += "arm64-v8a"
            abiFilters += "x86_64"
        }
    }

    signingConfigs {
        val keystoreFile = signingProperty("KEYSTORE_FILE")
        if (keystoreFile != null) {
            create("release") {
                storeFile = file(keystoreFile)
                storePassword = signingProperty("KEYSTORE_PASSWORD")
                keyAlias = signingProperty("KEY_ALIAS")
                keyPassword = signingProperty("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            signingConfigs.findByName("release")?.let { signingConfig = it }
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    lint {
        lintConfig = file("lint.xml")
    }
}

// The app shows the license texts in Settings > About > License, so every
// copy of the APK carries them. They are copied from the repo root at build
// time so there is one source for each.
abstract class CopyLicensesTask : DefaultTask() {
    @get:InputFiles
    abstract val licenseFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val target = outputDir.get().asFile.resolve("licenses")
        target.deleteRecursively()
        target.mkdirs()
        licenseFiles.forEach { it.copyTo(target.resolve(it.name)) }
    }
}

val copyLicenses = tasks.register<CopyLicensesTask>("copyLicenses") {
    licenseFiles.from(rootProject.file("LICENSE"), rootProject.file("LICENSE-MIT"), rootProject.file("LICENSE-RETICULUM"), rootProject.file("LICENSE-RNODE"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(copyLicenses, CopyLicensesTask::outputDir)

        // AGP 9 removed the legacy applicationVariants output API; the APK file
        // name is now set through the internal VariantOutputImpl.
        variant.outputs.forEach { output ->
            (output as? VariantOutputImpl)?.outputFileName?.set("btc-offgrid-$appVersionName.apk")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11
    }
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom("$rootDir/config/detekt/detekt.yml")
    parallel = true
    source.setFrom(
        "src/main/java/com/github/jvsena42/mandacaru"
    )
}

dependencies {
    detektPlugins(libs.detekt.compose.rules)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.compose.material3.adaptive)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.compose.navigation)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.gson)
    implementation(libs.jna) { artifact { type = "aar" } }

    implementation(libs.okhttp)
    implementation(libs.maxmind.db)
    implementation(libs.androidx.datastore.preferences)

    implementation(libs.zxing.core)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.mlkit.barcode.scanning)

    implementation(libs.hummingbird)
    implementation(libs.bdk.android)
    implementation(libs.kable.core)
    // Puts RNode on a radio over Bluetooth, for the bootloader that nRF52 radios have.
    implementation(libs.nordic.dfu)
    implementation(libs.meshtastic.sdk.core)
    implementation(libs.meshtastic.sdk.transport.ble)
    // Built from the reticulum folder. The Radio library workflow checks that it is the same file.
    implementation(files("libs/rnslink.aar"))

    implementation(project.dependencies.platform(libs.koin.bom))
    implementation(libs.koin.core)
    implementation(libs.koin.viewmodel)
    implementation(libs.koin.compose)
    implementation(libs.koin.android)
    implementation(libs.androidx.compose.material.icons.extended)

    testImplementation(libs.junit)
    testImplementation(libs.koin.test)
    testImplementation(libs.org.json)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockito.core)
    // The same BDK API built for the desktop JVM, so wallet code runs in unit tests.
    testImplementation(libs.bdk.jvm)
    testImplementation(libs.jna)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}

// Unit tests run on the desktop JVM: swap the Android builds of BDK and JNA, which carry
// only Android native libraries, for the desktop builds added above.
configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") || it.name.endsWith("UnitTestCompileClasspath") }
    .configureEach {
        exclude(group = "org.bitcoindevkit", module = "bdk-android")
    }
