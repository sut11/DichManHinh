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
        versionCode = 3
        versionName = "1.2"
        // Chỉ giữ bản cho điện thoại thật (bỏ x86 dành cho máy ảo) để file .apk nhẹ hơn.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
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

dependencies {
    // Nhận dạng chữ trong ảnh ngay trên máy (không gửi ảnh đi đâu). Mỗi bộ đọc được cả chữ La-tinh.
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")
}
