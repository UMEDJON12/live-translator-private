plugins { id("com.android.application") }
val pushEnabled = file("src/push/res/values/firebase.xml").isFile || providers.gradleProperty("testPushClient").isPresent
android {
    sourceSets.getByName("main") {
        if (pushEnabled) {
            kotlin.srcDir("src/push/kotlin")
            res.srcDir("src/push/res")
        } else kotlin.srcDir("src/localAlerts/kotlin")
    }
    if (pushEnabled) {
        sourceSets.getByName("debug").manifest.srcFile("src/push/AndroidManifest.xml")
        sourceSets.getByName("release").manifest.srcFile("src/push/AndroidManifest.xml")
    }
    namespace = "com.umedjon.livetranslator"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.umedjon.livetranslator"
        minSdk = 29
        targetSdk = 37
        versionCode = 2
        versionName = "1.0.1"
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
    if (pushEnabled) implementation("com.google.firebase:firebase-messaging:25.1.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.android.tools.build:apksig:9.2.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
