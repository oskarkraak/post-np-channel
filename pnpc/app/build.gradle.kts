import java.util.Properties

plugins {
    id("com.android.application")
}

// Release signing reads keystore.properties (not in git): storeFile, storePassword, keyAlias, keyPassword.
// The version lives in gradle.properties. Android installs a build as an update only if its
// versionCode is higher, so it is derived from the version: 1.2.3 becomes 10203.
val pnpcVersion = providers.gradleProperty("pnpcVersion").get()
val pnpcVersionCode = pnpcVersion.split(".").map(String::toInt).let { (major, minor, patch) ->
    require(minor < 100 && patch < 100) { "minor and patch must stay below 100" }
    major * 10_000 + minor * 100 + patch
}

val signing = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "pnpc.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "pnpc.app"
        minSdk = 29
        targetSdk = 36
        versionCode = pnpcVersionCode
        versionName = pnpcVersion
    }

    signingConfigs {
        if (signing.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(signing.getProperty("storeFile"))
                storePassword = signing.getProperty("storePassword")
                keyAlias = signing.getProperty("keyAlias")
                keyPassword = signing.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (signing.isNotEmpty()) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // English-only first version: texts are built in code.
        disable += setOf("SetTextI18n", "OldTargetApi", "GradleDependency")
    }

    packaging {
        resources.excludes += listOf("META-INF/versions/**", "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
    }
}

dependencies {
    implementation(project(":core"))
    testImplementation("junit:junit:4.13.2")
}
