import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Properties
import java.util.zip.ZipFile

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
    testOptions.unitTests.isIncludeAndroidResources = true
    testOptions.unitTests.all {
        it.maxHeapSize = "1024m"
        it.systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
    }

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

    androidResources {
        localeFilters += listOf("ru", "en")
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "DebugProbesKt.bin",
                "META-INF/*.version",
                "META-INF/androidx/**/LICENSE.txt",
                "kotlin/**/*.kotlin_builtins",
            )
        }
    }
}

androidComponents {
    beforeVariants { variantBuilder ->
        // Run the real Release policy tests without a machine-specific Gradle init script.
        variantBuilder.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
        if (variantBuilder.buildType == "debug") {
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

val verifyIsolatedAndroidTestDex = tasks.register("verifyIsolatedAndroidTestDex") {
    val apkFile = layout.buildDirectory.file(
        "outputs/apk/androidTest/isolatedDebug/app-isolatedDebug-androidTest.apk",
    )
    val extraForbidden = providers.gradleProperty("forbiddenAndroidTestClasses")
        .orElse("")
        .map { raw -> raw.split(",").map(String::trim).filter(String::isNotEmpty) }
    inputs.file(apkFile)
    inputs.property("extraForbidden", extraForbidden)
    doLast {
        val file = apkFile.get().asFile
        check(file.exists()) { "Missing androidTest APK: ${file.absolutePath}" }
        val forbiddenPrefixes = listOf(
            "Lcom/mirage/vpn/vpn/DeviceRecoveryCheck",
        ) + extraForbidden.get().map { name ->
            if (name.startsWith("L")) name else "L${name.replace('.', '/')}"
        }
        val requiredClasses = setOf(
            "Lcom/mirage/vpn/IsolatedTestRunner;",
            "Lcom/mirage/vpn/adaptive/RealTunStandTest;",
            "Lcom/mirage/vpn/adaptive/ProtectedUidProbeService;",
        )
        val classes = mutableSetOf<String>()
        ZipFile(file).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (!entry.name.matches(Regex("""classes\d*\.dex"""))) continue
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                val strIdsOff = bb.getInt(60)
                val typeIdsOff = bb.getInt(68)
                val classDefsSize = bb.getInt(96)
                val classDefsOff = bb.getInt(100)
                for (i in 0 until classDefsSize) {
                    val typeIdx = bb.getInt(classDefsOff + i * 32)
                    val strIdx = bb.getInt(typeIdsOff + typeIdx * 4)
                    var pos = bb.getInt(strIdsOff + strIdx * 4)
                    while ((bytes[pos].toInt() and 0x80) != 0) pos++
                    pos++
                    var end = pos
                    while (bytes[end].toInt() != 0) end++
                    classes.add(String(bytes, pos, end - pos, Charsets.UTF_8))
                }
            }
        }
        check(classes.isNotEmpty()) { "No DEX class_defs found in ${file.absolutePath}" }
        val foundForbidden = classes.filter { cls ->
            forbiddenPrefixes.any { prefix -> cls.startsWith(prefix) }
        }.sorted()
        check(foundForbidden.isEmpty()) {
            "Forbidden classes found in isolatedDebugAndroidTest APK: $foundForbidden"
        }
        val missingRequired = requiredClasses - classes
        check(missingRequired.isEmpty()) {
            "Required classes missing from isolatedDebugAndroidTest APK: $missingRequired"
        }
    }
}

tasks.configureEach {
    if (name == "assembleIsolatedDebugAndroidTest") {
        dependsOn(verifyIsolatedAndroidTestManifests)
        finalizedBy(verifyIsolatedAndroidTestDex)
    }
    if (name == "compileIsolatedDebugAndroidTestKotlin") {
        // Built-in Kotlin tasks implement PatternFilterable, not SourceTask.
        (this as org.gradle.api.tasks.util.PatternFilterable).exclude("**/DeviceRecoveryCheck.kt")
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
    add("testDebugImplementation", "org.robolectric:robolectric:4.16")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("junit:junit:4.13.2")
}
