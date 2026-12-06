plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// A felhős fordítás (GitHub Actions) ezeket -P kapcsolókkal adja át; helyben az alapértékek érvényesek.
fun prop(name: String, default: String = ""): String =
    (project.findProperty(name) as String?)?.takeIf { it.isNotBlank() } ?: default

val ciVersionCode = prop("versionCode", "1").toInt()
val keystoreFile = System.getenv("KEYSTORE_FILE")?.let { file(it) }?.takeIf { it.exists() }

android {
    namespace = "hu.cruze.launcher"
    compileSdk = 35

    defaultConfig {
        applicationId = "hu.cruze.launcher"
        minSdk = 29          // a fejegység Android 12 (API 31), de így régebbin is fut
        targetSdk = 34
        versionCode = ciVersionCode
        versionName = "1.0.$ciVersionCode"

        // Önfrissítés: honnan nézze az új verziót ("felhasználó/tároló"), és mi van most benne.
        buildConfigField("String", "UPDATE_REPO", "\"${prop("updateRepo")}\"")
        buildConfigField("String", "NATIVE_HASH", "\"${prop("nativeHash", "dev")}\"")
        buildConfigField("String", "WEB_HASH", "\"${prop("webHash", "dev")}\"")
        // Csak privát tárolónál kell: csak olvasási jogú GitHub-token a kiadások letöltéséhez.
        buildConfigField("String", "UPDATE_TOKEN", "\"${System.getenv("UPDATE_TOKEN") ?: ""}\"")
    }

    signingConfigs {
        create("release") {
            if (keystoreFile != null) {
                storeFile = keystoreFile
                storeType = "pkcs12"
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS") ?: "cruze"
                keyPassword = System.getenv("KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // A frissítésekhez mindig ugyanazzal a kulccsal kell aláírni (a GitHub titkos tárában van).
            // Kulcs nélkül (helyi próbafordítás) a debug kulcs megy.
            signingConfig = if (keystoreFile != null) signingConfigs.getByName("release")
                            else signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    // Az anthropic-java (Jackson, OkHttp) függőségei azonos META-INF fájlokat hoznak.
    packaging {
        resources.excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*",
            "META-INF/*.kotlin_module", "META-INF/versions/9/previous-compilation-data.bin")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.media:media:1.7.0")
    // Claude API (hangasszisztens)
    implementation("com.anthropic:anthropic-java:3.8.0")

    testImplementation("junit:junit:4.13.2")
}
