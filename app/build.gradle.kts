import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.reaream.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.reaream.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // Each device test starts from cleared app data, not from what earlier tests saved.
        testInstrumentationRunnerArguments["clearPackageData"] = "true"

        // YouTube OAuth: read client ID from local.properties
        val localPropsFile = rootProject.file("local.properties")
        val ytClientId = if (localPropsFile.exists()) {
            Properties().apply { localPropsFile.reader().use { load(it) } }
                .getProperty("youtube.client.id", "")
        } else {
            ""
        }
        // Reverse client ID for redirect scheme: "X.apps.googleusercontent.com" → "com.googleusercontent.apps.X"
        val reversedClientId = ytClientId.split(".").reversed().joinToString(".")
        val ytClientSecret = if (localPropsFile.exists()) {
            Properties().apply { localPropsFile.reader().use { load(it) } }
                .getProperty("youtube.client.secret", "")
        } else {
            ""
        }
        manifestPlaceholders["youtubeRedirectScheme"] = reversedClientId
        buildConfigField("String", "YOUTUBE_CLIENT_ID", "\"$ytClientId\"")
        buildConfigField("String", "YOUTUBE_CLIENT_SECRET", "\"$ytClientSecret\"")
    }
    // clearPackageData above needs the orchestrator, which runs each device test in its own process.
    testOptions.execution = "ANDROIDX_TEST_ORCHESTRATOR"

    signingConfigs {
        create("release") {
            val keystoreFile = System.getenv("KEYSTORE_FILE")
            if (!keystoreFile.isNullOrBlank()) {
                storeFile = file(keystoreFile)
                storePassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("KEY_ALIAS") ?: ""
                keyPassword = System.getenv("KEY_PASSWORD") ?: ""
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val keystoreFile = System.getenv("KEYSTORE_FILE")
            if (!keystoreFile.isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    lint {
        disable += setOf("GradleDependency", "AndroidGradlePluginVersion")
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.video)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.accompanist.permissions)
    implementation(libs.rootencoder.rtmp)
    implementation(libs.rootencoder.common)
    implementation(libs.security.crypto)
    implementation(libs.browser.customtabs)
    debugImplementation(libs.androidx.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    testImplementation(libs.mockk)
    testImplementation(libs.robolectric)

    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestUtil(libs.androidx.test.orchestrator)
    debugImplementation(libs.compose.ui.test.manifest)
}

// Robolectric would download its Android runtime in the middle of the tests, which fails the whole run when the
// network blips. Gradle fetches it beforehand, with its retries and cache, and Robolectric only reads the copy.
val robolectricRuntime: Configuration by configurations.creating { isTransitive = false }
dependencies { robolectricRuntime(libs.robolectric.android.all) }
val robolectricRuntimeJars = tasks.register<Sync>("robolectricRuntimeJars") {
    from(robolectricRuntime)
    into(layout.buildDirectory.dir("robolectric-runtime"))
}
tasks.withType<Test>().configureEach {
    dependsOn(robolectricRuntimeJars)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", robolectricRuntimeJars.get().destinationDir.absolutePath)
}
