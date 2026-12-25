import java.util.Properties
plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
// Fuer den Play Store: gradle -Pplay=/pfad/zu/schluessel.properties :app:bundleRelease
val play = (findProperty("play") as String?)?.let { pfad -> Properties().apply { file(pfad).inputStream().use { s -> this.load(s) } } }
android {
    namespace = "de.merkst.abfahrt"
    compileSdk = 36
    defaultConfig { applicationId = "de.merkst.abfahrt"; minSdk = 29; targetSdk = 36; versionCode = 14; versionName = "0.4.8" }
    signingConfigs {
        create("test") { storeFile = file("test.keystore"); storePassword = "android"; keyAlias = "test"; keyPassword = "android" }
        if (play != null) create("play") { storeFile = file(play.getProperty("storeFile")); storePassword = play.getProperty("storePassword"); keyAlias = play.getProperty("keyAlias"); keyPassword = play.getProperty("keyPassword") }
    }
    buildTypes { release { isMinifyEnabled = false; signingConfig = if (play != null) signingConfigs["play"] else if (file("test.keystore").exists()) signingConfigs["test"] else signingConfigs["debug"] } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    buildFeatures { buildConfig = true }
    if (play == null) packaging { dex { useLegacyPackaging = true } }
    testOptions { unitTests { isIncludeAndroidResources = true } }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("androidx.test:core:1.7.0")
}
