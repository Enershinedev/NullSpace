import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val appVersion = Properties().apply {
    rootProject.file("version.properties").inputStream().use { load(it) }
}
val releaseName = appVersion.getProperty("VERSION_NAME")
val releaseCode = appVersion.getProperty("VERSION_CODE").toInt()
require(releaseName.matches(Regex("""(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)"""))) {
    "VERSION_NAME must be MAJOR.MINOR.PATCH"
}
require(releaseCode in 1..2_100_000_000) { "Invalid Android VERSION_CODE" }

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties()
val hasReleaseKeystore = keystorePropsFile.exists().also { exists ->
    if (exists) {
        keystorePropsFile.inputStream().use { keystoreProps.load(it) }
    }
}

android {
    namespace = "com.mirage.vpn"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.mirage.vpn"
        minSdk = 29
        targetSdk = 36
        testInstrumentationRunner = "com.mirage.vpn.IsolatedTestRunner"
        versionCode = releaseCode
        versionName = releaseName

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    testBuildType = "isolatedDebug"

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        create("isolatedDebug") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".isolated"
            matchingFallbacks += listOf("debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

androidComponents {
    beforeVariants { variantBuilder ->
        if (variantBuilder.buildType == "debug") {
            variantBuilder.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
            variantBuilder.androidTest.enable = false
        }
    }
    onVariants { variant ->
        variant.androidTest?.let {
            check(variant.name == "isolatedDebug") {
                "androidTest must only target 'isolatedDebug', got '${variant.name}'"
            }
        }
    }
}

val verifyIsolatedAndroidTestManifests = tasks.register("verifyIsolatedAndroidTestManifests") {
    dependsOn(
        "processDebugMainManifest",
        "processIsolatedDebugMainManifest",
        "processIsolatedDebugAndroidTestManifest",
    )
    val debugManifestFile = layout.buildDirectory.file(
        "intermediates/merged_manifest/debug/processDebugMainManifest/AndroidManifest.xml",
    )
    val appManifestFile = layout.buildDirectory.file(
        "intermediates/merged_manifest/isolatedDebug/processIsolatedDebugMainManifest/AndroidManifest.xml",
    )
    val testManifestFile = layout.buildDirectory.file(
        "intermediates/packaged_manifests/isolatedDebugAndroidTest/processIsolatedDebugAndroidTestManifest/AndroidManifest.xml",
    )
    inputs.files(debugManifestFile, appManifestFile, testManifestFile)
    doLast {
        val debugXml = debugManifestFile.get().asFile.readText()
        val appXml = appManifestFile.get().asFile.readText()
        val testXml = testManifestFile.get().asFile.readText()
        check(debugXml.contains("""package="com.mirage.vpn"""")) {
            "Expected debug app manifest package='com.mirage.vpn'"
        }
        check(appXml.contains("""package="com.mirage.vpn.isolated"""")) {
            "Expected isolatedDebug app manifest package='com.mirage.vpn.isolated'"
        }
        check(testXml.contains("""package="com.mirage.vpn.isolated.test"""")) {
            "Expected isolatedDebugAndroidTest manifest package='com.mirage.vpn.isolated.test'"
        }
        check(testXml.contains("""android:targetPackage="com.mirage.vpn.isolated"""")) {
            "Expected isolatedDebugAndroidTest android:targetPackage='com.mirage.vpn.isolated'"
        }
        check(!testXml.contains("""android:targetPackage="com.mirage.vpn"""")) {
            "androidTest manifest must never target production package 'com.mirage.vpn'"
        }
        check(testXml.contains("""android:name="com.mirage.vpn.IsolatedTestRunner"""")) {
            "Expected isolatedDebugAndroidTest runner='com.mirage.vpn.IsolatedTestRunner'"
        }
    }
}

tasks.configureEach {
    if (name == "assembleIsolatedDebugAndroidTest") {
        dependsOn(verifyIsolatedAndroidTestManifests)
    }
    if (name == "compileIsolatedDebugAndroidTestKotlin" && this is org.gradle.api.tasks.SourceTask) {
        // Exclude untracked local device scratch file from the official isolated androidTest APK
        // without modifying or hiding any tracked test.
        exclude("**/DeviceRecoveryCheck.kt")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

dependencies {
    implementation(fileTree("libs") { include("*.aar") })
    implementation(platform("androidx.compose:compose-bom:2025.12.00"))
    implementation("androidx.compose.ui:ui")
    debugImplementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("junit:junit:4.13.2")
}
