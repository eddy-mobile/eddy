plugins {
    id("com.android.application")
}

// The "shell": a precompiled WebView app. The installer turns it into a user app ON THE PHONE
// by rewriting package name / label / version in the binary manifest, swapping the icon and
// adding the user's web files under assets/www/. Built once, unsigned, bundled in the installer.
android {
    namespace = "app.eddy.shell"
    compileSdk = 37

    defaultConfig {
        // Placeholders patched on the device (see installer ShellPackager).
        applicationId = "app.placeholder.eddyshell"
        minSdk = 28
        targetSdk = 37          // >= 34 is required for updates without confirmation
        versionCode = 1
        versionName = "0.0.0-placeholder"
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            isCrunchPngs = false   // keep the icon marker chunk intact
            signingConfig = null
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
