plugins { id("com.android.application") }
android {
    namespace = "com.umedjon.livetranslator"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.umedjon.livetranslator"
        minSdk = 29
        targetSdk = 37
        versionCode = 10
        versionName = "1.4.1"
    }
    signingConfigs {
        create("production") {
            System.getenv("SIGNING_PATH")?.let { storeFile = file(it) }
            storePassword = System.getenv("SIGNING_PASSWORD")
            keyAlias = "live-translator"
            keyPassword = System.getenv("SIGNING_PASSWORD")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("production")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    implementation("androidx.core:core:1.16.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.android.tools.build:apksig:9.2.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
