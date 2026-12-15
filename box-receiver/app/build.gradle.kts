plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "io.github.jqssun.airplay"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.underthinker.caster"
        minSdk = 23
        targetSdk = 25          // box runs Android 7.1; keeps old-style permissions/services simple
        versionCode = 40
        versionName = "0.4-caster"
        ndk { abiFilters += "armeabi-v7a" }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint { abortOnError = false; checkReleaseBuilds = false }

    dependenciesInfo { includeInApk = false; includeInBundle = false }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.datastore.prefs)
    implementation(libs.androidx.media)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.transformer)
    implementation(libs.kotlinx.coroutines)
}
