plugins {
    id("com.android.application")
}

android {
    namespace = "pnpc.entropycheck"
    compileSdk = 36

    defaultConfig {
        applicationId = "pnpc.entropycheck"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
