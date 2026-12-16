plugins {
    id("com.android.application")
}

android {
    namespace = "app.nefgpstrack"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "app.nefgpstrack"
        minSdk = 26
        targetSdk = 35
        versionCode = 17
        versionName = "1.5.5+17"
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
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation("androidx.core:core:1.18.0")
    implementation("androidx.core:core-location-altitude:1.0.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")
}
