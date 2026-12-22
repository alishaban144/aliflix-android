plugins {
    id("com.android.library")
}

android {
    namespace = "com.aliflix.tvlink"
    compileSdk = 37
    defaultConfig { minSdk = 29 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.media3:media3-datasource:1.11.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250107")
}
