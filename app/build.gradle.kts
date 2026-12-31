plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "com.shyntax.audio"
    compileSdk = 35
    ndkVersion = rootProject.file("scripts/ndk-version.txt").readText().trim()
    defaultConfig {
        applicationId = "com.shyntax.audio"
        minSdk = 26
        targetSdk = 35
        versionCode = 32
        versionName = "2.0.0-beta.12"
        // Batch 1+2 automated tests (instrumented). Test-only setting; it
        // does not change the shipped app.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs {
        create("release") {
            val storePath = System.getenv("ANDROID_KEYSTORE_PATH")
            storeFile = if (storePath.isNullOrBlank()) file("release-keystore.jks") else file(storePath)
            storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("ANDROID_KEY_ALIAS")
            keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
        }
    }
    buildTypes {
        getByName("debug") {
            applicationIdSuffix = ".debug"
        }
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions {
        unitTests {
            // Robolectric Compose tests need the merged Android resources.
            isIncludeAndroidResources = true
            all {
                // Avoid Maven Central HTTP 429 when Robolectric fetches android-all jars (run 52029579402).
                it.systemProperty(
                    "robolectric.dependency.repo.url",
                    "https://maven-central.storage-download.googleapis.com/maven2"
                )
                // CI is the only place these tests can run, so a failure
                // there has to carry its full stack trace in the log
                // instead of just the test's own line.
                it.testLogging {
                    events("passed", "failed", "skipped")
                    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
                    showStackTraces = true
                    showCauses = true
                    showStandardStreams = true
                }
            }
        }
    }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.documentfile:documentfile:1.0.1")

    // Use the same checked-out Media3 1.5.1 source modules as the FFmpeg decoder.
    // Mixing Maven Media3 artifacts with source modules duplicates classes
    // (for example androidx.media3.common.AdOverlayInfo$Builder) during D8.
    implementation(project(":media3-lib-exoplayer"))
    implementation(project(":media3-lib-session"))
    implementation(project(":media3-lib-ui"))
    implementation(project(":media3-lib-decoder-ffmpeg"))

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.google.guava:guava:33.3.1-android")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Batch 1+2 automated tests. There is no gradle/libs.versions.toml in
    // this project (checked before adding anything), dependencies are inline
    // above, and none of these test artifacts existed yet, so nothing is
    // duplicated. AGP stays at 8.7.3 and Kotlin at 2.0.21 (root build file);
    // no production dependency or plugin version is changed. Compose test
    // artifacts take their version from the same compose-bom as production.
    testImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.compose.ui:ui-test")

    androidTestImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:core-ktx:1.6.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation("androidx.test.espresso:espresso-intents:3.6.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.compose.ui:ui-test")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
