plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.google.services)
}

android {
    namespace = "com.mishora.recorder"
    compileSdk = 34

    defaultConfig {
        // TODO: switch to applicationId "com.mishora.recorder" once a matching
        // Android app is registered in the Firebase console and google-services.json
        // is updated — otherwise FCM push notifications stop working.
        applicationId = "tech.tequity.record.recorder"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Production backend; overridden for every build type below while the
        // backend has no real deployed domain yet — all builds currently point
        // at the developer's own machine on the local network (explicit, deliberate
        // choice; see network_security_config.xml for the matching cleartext scope).
        buildConfigField("String", "BACKEND_BASE_URL", "\"https://record-vdwc.onrender.com/\"")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            storeFile = file("../keystore/recorder-release.keystore.jks")
            storePassword = "recorder-release-pass-2026"
            keyAlias = "recorder"
            keyPassword = "recorder-release-pass-2026"
        }
    }

    buildTypes {
        debug {
            // 10.0.2.2 is the standard Android emulator alias for the host machine's localhost;
            // 3000 matches the backend's default PORT (see backend/.env.example).
            // 10.0.2.2 ONLY works on an emulator: to test on a physical phone, override this
            // with your host machine's LAN IP (e.g. "http://192.168.1.20:3000") AND add that IP
            // to src/main/res/xml/network_security_config.xml, which permits cleartext HTTP
            // just for the listed known hosts.
            buildConfigField("String", "BACKEND_BASE_URL", "\"https://record-vdwc.onrender.com/\"")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }
}

dependencies {
    implementation(project(":common"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}
