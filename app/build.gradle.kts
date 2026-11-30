plugins {
    id("com.android.application")
}

android {
    namespace = "com.dichmanhinh.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.dichmanhinh.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Ký bằng khóa debug để file .apk cài thẳng vào điện thoại được.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
