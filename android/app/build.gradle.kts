plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    // Reads google-services.json: the Firebase project notifications are pushed through.
    alias(libs.plugins.google.services)
}

android {
    testOptions {
        unitTests {
            // Robolectric needs the merged resources, fonts included.
            isIncludeAndroidResources = true
            all { test ->
                test.maxHeapSize = "3g"
                // Where the JVM screenshots are written.
                test.systemProperty("nuo.shots", layout.buildDirectory.dir("shots").get().asFile.absolutePath)
                // Every screenshot, not only the kept ones: ./gradlew ... -Pnuo.allShots
                if (project.hasProperty("nuo.allShots")) test.systemProperty("nuo.allShots", "true")
            }
        }
    }
    namespace = "com.alayshoo.nuo"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.alayshoo.nuo"
        minSdk = 26
        targetSdk = 36
        // CI passes its run number so each build counts up; local builds stay at 1.
        val buildNumber = System.getenv("NUO_BUILD_NUMBER")?.toIntOrNull() ?: 1
        versionCode = buildNumber
        // MAJOR.MINOR.PATCH, raised as a pull request is merged (see .claude/skills/independent-review-merge).
        versionName = "0.16.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Release builds are signed with your own key when these are set (see README), so every
    // update installs over the previous one. Without them the debug key is used.
    // CI passes secrets that aren't set as empty strings, so blank counts as unset.
    fun env(name: String): String? = System.getenv(name)?.takeIf { it.isNotBlank() }
    val keystorePath = env("NUO_KEYSTORE")
    signingConfigs {
        if (keystorePath != null) {
            create("nuo") {
                storeFile = file(keystorePath)
                storePassword = env("NUO_KEYSTORE_PASSWORD")
                keyAlias = env("NUO_KEY_ALIAS") ?: "nuo"
                keyPassword = env("NUO_KEY_PASSWORD") ?: env("NUO_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("nuo") ?: signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        compose = true
    }

    // Each of Bouncy Castle's jars brings the same licence.
    packaging { resources.pickFirsts += "META-INF/LICENSE.md" }

    // The demo ledger, for screenshots on the JVM and on a device; the app itself only shows the server's data.
    sourceSets {
        getByName("test").kotlin.directories.add("src/sharedTest/java")
        getByName("androidTest").kotlin.directories.add("src/sharedTest/java")
    }

}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    // Talking to the Nuo server: JSON trees, the passphrase's Argon2id, the Keystore behind a biometric.
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    // Post-quantum TLS to the server.
    implementation(libs.bouncycastle)
    implementation(libs.bouncycastle.tls)
    implementation(libs.argon2kt)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.fragment)
    // Reading what the phone already knows about the body: steps, sleep, heart rate and the rest.
    implementation(libs.health.connect)
    // Notifications pushed by the server, arriving with the app closed.
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    // Screenshots on the JVM (Robolectric native graphics): ./gradlew :app:testDebugUnitTest
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.robolectric)

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
