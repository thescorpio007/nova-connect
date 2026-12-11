import java.util.Properties

plugins { id("com.android.application") }

val buildNo: Int = (System.getenv("NOVA_BUILD") ?: "1").toInt()
val buildLabel: String = String.format("%02d", buildNo)

// The signing key is decrypted by the GitHub workflow with the NOVA_CONNECT_KEY secret.
val signProps = Properties().apply {
    val f = rootProject.file("keystore/signing.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.nova.connect"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.nova.connect"
        minSdk = 21
        // Deliberately 28 (Android 9 rules): Android blocks silent Wi-Fi switching for apps targeting 29+.
        targetSdk = 28
        versionCode = buildNo
        versionName = "1.0 · build $buildLabel"
    }
    signingConfigs {
        create("release") {
            val ks = rootProject.file("keystore/nova-connect.jks")
            if (ks.exists()) {
                storeFile = ks
                storePassword = signProps.getProperty("password")
                keyAlias = "novaconnect"
                keyPassword = signProps.getProperty("password")
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            val ks = rootProject.file("keystore/nova-connect.jks")
            signingConfig = if (ks.exists()) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    lint { abortOnError = false; checkReleaseBuilds = false }
    applicationVariants.all {
        outputs.all {
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName = "NovaConnect-1.0-build-$buildLabel.apk"
        }
    }
}

dependencies {
    // Only for the Shizuku test: delivers the helper app's connection to Nova.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
