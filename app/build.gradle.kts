plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// The CI allocator advances this persisted counter before every signed Beta APK build.
val betaVersionCodeFile = rootProject.file("versioning/beta-version-code.txt")
check(betaVersionCodeFile.isFile) {
    "Missing versioning/beta-version-code.txt; refusing to build Beta with an implicit versionCode."
}
val betaVersionCode = betaVersionCodeFile.readText().trim().toIntOrNull()
    ?: error("Invalid Beta versionCode in versioning/beta-version-code.txt")

android {
    namespace = "org.droidpy.next"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.droidpy.next"
        minSdk = 29
        targetSdk = 35
        versionCode = 21237
        versionName = "2.0.0"

        // DroidPy ships only the official ARM64 Termux bootstrap. Avoid packaging
        // unused emulator ABIs into the APK.
        ndk {
            abiFilters += setOf("arm64-v8a")
        }
    }

    flavorDimensions += "channel"

    productFlavors {
        create("stable") {
            dimension = "channel"
            versionCode = 21237
            versionName = "2.0.0"
        }
        create("beta") {
            dimension = "channel"
            applicationIdSuffix = ".beta"
            versionCode = betaVersionCode
            versionName = "2.0.0-Beta"
            // Termux executes native binaries from files/usr. Android 10 blocks
            // execve() from an app's writable home directory for targetSdk 29+,
            // so keep Beta at API 28 (matching the working legacy DroidPy project).
            // This also retains legacy shared-storage path access on Android 10–13.
            targetSdk = 28
        }
    }

    signingConfigs {
        create("release") {
            val storeFilePath = System.getenv("DROIDPY_STORE_FILE")
            if (!storeFilePath.isNullOrBlank()) {
                storeFile = file(storeFilePath)
                storePassword = System.getenv("DROIDPY_STORE_PASSWORD")
                keyAlias = System.getenv("DROIDPY_KEY_ALIAS")
                keyPassword = System.getenv("DROIDPY_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
            // R8 removes unused Compose/Material icon and AndroidX code from release DEX.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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

    kotlinOptions {
        jvmTarget = "17"
    }
}


 
dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(project(":terminal-view"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation(libs.androidx.webkit)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation("androidx.compose.material:material-icons-extended")

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
