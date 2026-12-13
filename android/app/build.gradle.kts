import java.util.Properties

plugins {
    id("com.android.application")
}

// SpaceView: the signing key stays in the VirtuaMouse project (never copied here), so this APK installs on top of the
// VirtuaMouse one. keystore.properties is looked up, in this order, at: -PvmKeystoreProperties=<file>, the environment
// variable VM_KEYSTORE_PROPERTIES, android/keystore.properties, and the original project next to SpaceView
// (VirtuaMouse/app/android/keystore.properties). "storeFile" inside it is relative to THAT file.
// Nothing found (or the .jks is missing) => the release APK is signed with the debug key and a warning is printed.
val keystorePropertiesFile: File? = listOfNotNull(
    (findProperty("vmKeystoreProperties") as String?)?.let { File(it) },
    System.getenv("VM_KEYSTORE_PROPERTIES")?.let { File(it) },
    rootProject.file("keystore.properties"),
    rootProject.file("../../../VirtuaMouse/app/android/keystore.properties"),
).firstOrNull { it.isFile }
val keystoreProperties = Properties().apply {
    keystorePropertiesFile?.inputStream()?.use { load(it) }
}
val releaseStoreFile: File? = keystorePropertiesFile?.let { props ->
    keystoreProperties.getProperty("storeFile")?.let { path ->
        File(path).let { if (it.isAbsolute) it else File(props.parentFile, path) }
    }
}?.takeIf { it.isFile }
val releaseSigned = releaseStoreFile != null
if (!releaseSigned) {
    logger.warn("SpaceView: signing key not found (keystore.properties): the release APK is signed with the DEBUG key.")
}

// Version numbers come from the root version.json (one version for the Windows app and this one,
// {"major":1,"minor":0,"build":N}). Missing or unreadable file => 1.0.0.
// versionCode = max(build, 1), versionName = "major.minor.build".
val versionFile = rootProject.file("../version.json")
val versionText = if (versionFile.exists()) versionFile.readText() else ""
fun versionPart(name: String): Int =
    Regex("\"$name\"\\s*:\\s*(\\d+)").find(versionText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
val vMajor = if (versionText.isBlank()) 1 else versionPart("major")
val vMinor = versionPart("minor")
val vBuild = versionPart("build")

android {
    namespace = "com.virtuamouse.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.virtuamouse.android"
        minSdk = 26
        targetSdk = 35
        versionCode = maxOf(vBuild, 1)
        versionName = "$vMajor.$vMinor.$vBuild"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            if (releaseSigned) {
                storeFile = releaseStoreFile
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName(if (releaseSigned) "release" else "debug")
            // MediaPipe ships native libraries for four ABIs (~40 MB each pair): real phones only need ARM.
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        // The MediaPipe model is memory-mapped from the APK: it must stay uncompressed.
        noCompress += "task"
    }

    testOptions {
        unitTests {
            // Robolectric needs the merged resources / manifest on the unit-test classpath.
            isIncludeAndroidResources = true
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    // Camera frames for the hand-gesture and SpaceView screens (processed on the phone only).
    val cameraxVersion = "1.4.2"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")

    // Hand gestures: MediaPipe HandLandmarker (offline; the model hand_landmarker.task is bundled in assets/).
    implementation("com.google.mediapipe:tasks-vision:1.3.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")

    // Activity smoke tests on the JVM (launch every screen, flip every setting).
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.test.ext:junit:1.2.1")
}
