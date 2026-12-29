import java.util.Properties

plugins { id("com.android.application") }

val signing = Properties().apply {
    val f = rootProject.file("signing/keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "ca.smstravel"
    compileSdk = 36
    defaultConfig {
        applicationId = "ca.smstravel"
        minSdk = 26
        // Do not raise to 37: Android 17 then withholds every SMS containing a code for three hours.
        //noinspection OldTargetApi
        targetSdk = 36
        versionCode = 8
        versionName = "1.7.0"
        buildConfigField("String", "TELEGRAM_BASE", "\"https://api.telegram.org\"")
        buildConfigField("String", "RCS_PACKAGES", "\"com.google.android.apps.messaging\"")
    }
    signingConfigs {
        if (signing.isNotEmpty()) create("release") {
            storeFile = rootProject.file("signing/" + signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("storePassword")
        }
    }
    buildTypes {
        // Test build: talks to the mock server in tools/mock_server.py on the emulator host.
        debug {
            applicationIdSuffix = ".debug"
            buildConfigField("String", "TELEGRAM_BASE", "\"https://10.0.2.2:8443\"")
            // Lets "adb shell cmd notification post" stand in for an RCS chat.
            buildConfigField("String", "RCS_PACKAGES", "\"com.google.android.apps.messaging,com.android.shell\"")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.work:work-runtime:2.11.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
