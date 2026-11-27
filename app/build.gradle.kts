plugins {
    id("com.android.application")
}

android {
    namespace = "dev.nyxian.hwtest"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.nyxian.hwtest"
        minSdk = 34
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

kotlin {
    jvmToolchain(17)
}
