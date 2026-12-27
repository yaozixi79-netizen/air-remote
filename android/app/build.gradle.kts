import org.gradle.api.GradleException

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseStoreFile = System.getenv("AIRREMOTE_SIGNING_STORE_FILE")?.trim().orEmpty()
val releaseStorePassword = System.getenv("AIRREMOTE_SIGNING_STORE_PASSWORD")?.trim().orEmpty()
val releaseKeyAlias = System.getenv("AIRREMOTE_SIGNING_KEY_ALIAS")?.trim().orEmpty()
val releaseKeyPassword = System.getenv("AIRREMOTE_SIGNING_KEY_PASSWORD")?.trim().orEmpty()
val hasReleaseSigning = releaseStoreFile.isNotEmpty() &&
    releaseStorePassword.isNotEmpty() &&
    releaseKeyAlias.isNotEmpty() &&
    releaseKeyPassword.isNotEmpty()

android {
    namespace = "com.airremote"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.airremote.client"
        minSdk = 26
        targetSdk = 34
        versionCode = 4
        versionName = "1.2.0"
        buildConfigField("String", "GITHUB_REPO", "\"yaozixi79-netizen/air-remote\"")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseStoreFile)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                null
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
}

val verifyReleaseSigning = tasks.register("verifyReleaseSigning") {
    doLast {
        val missing = mutableListOf<String>()
        if (releaseStoreFile.isEmpty()) missing.add("AIRREMOTE_SIGNING_STORE_FILE")
        if (releaseStorePassword.isEmpty()) missing.add("AIRREMOTE_SIGNING_STORE_PASSWORD")
        if (releaseKeyAlias.isEmpty()) missing.add("AIRREMOTE_SIGNING_KEY_ALIAS")
        if (releaseKeyPassword.isEmpty()) missing.add("AIRREMOTE_SIGNING_KEY_PASSWORD")
        if (missing.isNotEmpty()) {
            throw GradleException(
                "Release build requires signing environment variables: ${missing.joinToString(", ")}. " +
                    "Debug tests and debug builds (testDebugUnitTest / assembleDebug) do not require release signing."
            )
        }
        val keystoreFile = file(releaseStoreFile)
        if (!keystoreFile.isFile) {
            throw GradleException("Release keystore file not found: ${keystoreFile.absolutePath}")
        }
    }
}

tasks.matching { task ->
    val n = task.name
    n.endsWith("Release") && (
        n.startsWith("assemble") ||
            n.startsWith("bundle") ||
            n.startsWith("package") ||
            n.startsWith("validateSigning")
        )
}.configureEach {
    dependsOn(verifyReleaseSigning)
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
