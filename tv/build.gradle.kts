plugins {
    id("com.android.application")
}

val signingValues = listOf("ALIFLIX_KEYSTORE_FILE", "ALIFLIX_KEYSTORE_PASSWORD",
    "ALIFLIX_KEY_ALIAS", "ALIFLIX_KEY_PASSWORD").map(System::getenv)

android {
    namespace = "com.aliflix.tv"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.aliflix.tv"
        minSdk = 29
        targetSdk = 36
        versionCode = 2
        versionName = "1.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    sourceSets.getByName("androidTest").assets.srcDir(rootProject.file("app/src/androidTestMobile/assets"))
    packaging.resources.merges += "META-INF/LICENSE.md"
    packaging.resources.excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    val production = if (signingValues.all { !it.isNullOrBlank() }) signingConfigs.create("aliflixRelease") {
        storeFile = file(requireNotNull(signingValues[0]))
        storePassword = signingValues[1]
        keyAlias = signingValues[2]
        keyPassword = signingValues[3]
    } else null
    buildTypes {
        release {
            signingConfig = production
        }
    }
}

tasks.matching { it.name == "packageRelease" }.configureEach {
    doFirst { check(signingValues.all { !it.isNullOrBlank() }) { "TV production signing is required." } }
}

dependencies {
    implementation(project(":tv-link"))
    implementation("com.google.zxing:core:3.5.3")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.87")
    implementation("androidx.core:core-ktx:1.19.0")
    implementation("androidx.activity:activity:1.13.0")
    listOf("exoplayer", "exoplayer-hls", "session", "ui").forEach {
        implementation("androidx.media3:media3-$it:1.11.0")
    }
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250107")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.7.0")
}
