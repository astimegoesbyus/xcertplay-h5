plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val localAuthenticationAssets = providers.environmentVariable("DIPLAY_AUTH_ASSETS_DIR")
    .orNull?.let { file(it).canonicalFile }

android {
    namespace = "com.shilapi.xcertplay"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.shilapi.xcertplay"
        minSdk = 28
        targetSdk = 37
        versionCode = 1204
        versionName = "1.2.4"

    }

    signingConfigs {
        create("release") {
            storeFile = file(
                providers.environmentVariable("ANDROID_KEYSTORE_PATH")
                    .getOrElse("missing-release-keystore.jks"),
            )
            storePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").getOrElse("")
            keyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").getOrElse("")
            keyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").getOrElse("")
        }
    }

    localAuthenticationAssets?.let {
        sourceSets.getByName("main").assets.srcDir(it)
    }

    buildTypes {
        debug {
            if (providers.environmentVariable("ANDROID_KEYSTORE_PATH").isPresent) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        release {
            optimization {
                enable = false
            }
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

val verifyStandaloneAuthentication by tasks.registering {
    doLast {
        val root = providers.environmentVariable("DIPLAY_AUTH_ASSETS_DIR").orNull
            ?.let { file(it).canonicalFile }
            ?: error("DIPLAY_AUTH_ASSETS_DIR must point to the supplied offline-mfi asset directory")
        val directory = root.resolve("offline-mfi")
        val identity = directory.resolve("identity.pk8")
        val certificate = directory.resolve("certificate.p7b")
        check(identity.isFile && identity.length() > 0) { "Missing ${identity.absolutePath}" }
        check(certificate.isFile && certificate.length() > 0) { "Missing ${certificate.absolutePath}" }
        val allowed = setOf("identity.pk8", "certificate.p7b")
        directory.listFiles()?.filter { it.isFile }?.forEach {
            check(it.name in allowed) { "Unexpected credential container: ${it.absolutePath}" }
        }
    }
}

tasks.matching { it.name == "assembleRelease" }.configureEach {
    mustRunAfter(verifyStandaloneAuthentication)
}

tasks.register("assembleStandaloneRelease") {
    group = "build"
    description = "Build the H5 1.2.4 release APK with explicitly supplied Software-MFi assets."
    dependsOn(verifyStandaloneAuthentication, "assembleRelease")
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(project(":common"))
    implementation(project(":shared"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.app.projected)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
