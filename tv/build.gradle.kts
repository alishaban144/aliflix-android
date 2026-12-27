plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val signingValues = listOf("ALIFLIX_KEYSTORE_FILE", "ALIFLIX_KEYSTORE_PASSWORD",
    "ALIFLIX_KEY_ALIAS", "ALIFLIX_KEY_PASSWORD").map(System::getenv)
val recommendationBaseUrl = providers.gradleProperty("ALIFLIX_RECOMMENDATION_BASE_URL")
    .orElse("https://aliflix-recommendations.equable-equipment.workers.dev")
    .get()
require(recommendationBaseUrl.matches(Regex("https://[A-Za-z0-9.:/_-]+")))

android {
    namespace = "com.aliflix.tv"
    compileSdk = 37
    defaultConfig {
        applicationId = "com.aliflix.tv"
        minSdk = 29
        targetSdk = 36
        versionCode = 9
        versionName = "2.5.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "CATALOG_BASE_URL", "\"$recommendationBaseUrl\"")
    }
    buildFeatures {
        compose = true
        buildConfig = true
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
        getByName("debug") {
            providers.gradleProperty("aliflix.testApplicationIdSuffix").orNull?.let { applicationIdSuffix = it }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = production
        }
    }
}

tasks.matching { it.name == "packageRelease" }.configureEach {
    doFirst { check(signingValues.all { !it.isNullOrBlank() }) { "TV production signing is required." } }
}

dependencies {
    implementation(project(":tv-link"))
    val composeBom = platform("androidx.compose:compose-bom:2026.06.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jsoup:jsoup:1.19.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")
    implementation("com.google.zxing:core:3.5.3")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.87")
    implementation("androidx.core:core-ktx:1.19.0")
    implementation("androidx.webkit:webkit:1.17.0")
    implementation("androidx.activity:activity:1.13.0")
    listOf("exoplayer", "exoplayer-hls", "datasource-okhttp", "session", "ui").forEach {
        implementation("androidx.media3:media3-$it:1.11.0")
    }
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250107")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.7.0")
}
