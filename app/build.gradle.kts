import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Release signing credentials come ONLY from the environment or a gitignored
// keystore.properties (see .gitignore) — never hardcoded, never committed.
//   NOTECOACH_KEYSTORE / NOTECOACH_KEYSTORE_PASSWORD / NOTECOACH_KEY_ALIAS / NOTECOACH_KEY_PASSWORD
// or keystore.properties with keys: keystore, storePassword, keyAlias, keyPassword
// Public builds have neither, so `release` stays unsigned there.
val keystoreProps = Properties().also { p ->
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { p.load(it) }
}
fun signSetting(prop: String, env: String): String? =
    System.getenv(env) ?: keystoreProps.getProperty(prop)

android {
    namespace = "com.notecoach.app"
    compileSdk = 36

    signingConfigs {
        create("release") {
            val ks = signSetting("keystore", "NOTECOACH_KEYSTORE") ?: return@create
            storeFile = file(ks)
            storePassword = signSetting("storePassword", "NOTECOACH_KEYSTORE_PASSWORD")
            keyAlias = signSetting("keyAlias", "NOTECOACH_KEY_ALIAS")
            keyPassword = signSetting("keyPassword", "NOTECOACH_KEY_PASSWORD")
        }
    }

    defaultConfig {
        applicationId = "com.notecoach.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "0.2.1"
        // Empty by default (public build). Personal builds may pass
        // -PnotecoachApiUrl=... -PnotecoachApiKey=... — never commit real values.
        buildConfigField("String", "DEFAULT_API_URL", "\"${project.findProperty("notecoachApiUrl") ?: ""}\"")
        buildConfigField("String", "DEFAULT_API_KEY", "\"${project.findProperty("notecoachApiKey") ?: ""}\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (signSetting("keystore", "NOTECOACH_KEYSTORE") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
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
}

dependencies {
    implementation(project(":shared"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.kotlinx.coroutines.android)
    debugImplementation(libs.androidx.ui.tooling)
    testImplementation(libs.junit)
    testImplementation("org.json:json:20240303")
}