import java.util.Properties

plugins {
    id("com.android.application")
}

// Release signing: ~/.config/eddy/release.properties (storeFile, storePassword, keyAlias, keyPassword),
// never in the repository. Without it, release builds are left unsigned.
val releaseProps = Properties().apply {
    val f = file(System.getProperty("user.home") + "/.config/eddy/release.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "app.eddy"
    compileSdk = 37

    defaultConfig {
        applicationId = "app.eddy"
        minSdk = 28
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    signingConfigs {
        if (releaseProps.isNotEmpty()) {
            create("release") {
                storeFile = file(releaseProps.getProperty("storeFile"))
                storePassword = releaseProps.getProperty("storePassword")
                keyAlias = releaseProps.getProperty("keyAlias")
                keyPassword = releaseProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf("META-INF/versions/**")
    }
}

// The precompiled web "shell" APK is bundled as assets/shell.apk: the installer turns it into
// the user's apps on the phone (see ShellPackager).
val shellAssetsDir = layout.buildDirectory.dir("generated/shellAssets")
val copyShellApk = tasks.register<Copy>("copyShellApk") {
    dependsOn(":shell:assembleRelease")
    from(project(":shell").layout.buildDirectory.file("outputs/apk/release/shell-release-unsigned.apk"))
    into(shellAssetsDir)
    rename { "shell.apk" }
}
android.sourceSets.getByName("main").assets.srcDir(file("build/generated/shellAssets"))
tasks.named("preBuild") { dependsOn(copyShellApk) }

dependencies {
    // Google's APK signing library, the same code that powers `apksigner`.
    implementation("com.android.tools.build:apksig:9.5.1")
    // Wake-ups by push from Eddy's relay. Configured by res/values/firebase.xml (no google-services plugin).
    implementation("com.google.firebase:firebase-messaging:24.1.0")
}
