plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.nova.files"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.nova.files"
        minSdk = 26
        targetSdk = 35
        versionCode = 26
        versionName = "0.10.0-settings-hardening"
        val googleClientId = (project.findProperty("nova.googleClientId") as String?).orEmpty()
        val dropboxAppKey = (project.findProperty("nova.dropboxAppKey") as String?).orEmpty()
        buildConfigField("String", "GOOGLE_CLIENT_ID", "\"$googleClientId\"")
        buildConfigField("String", "DROPBOX_APP_KEY", "\"$dropboxAppKey\"")
        manifestPlaceholders["dropboxScheme"] = "db-$dropboxAppKey"
    }

    // Release key is NOT in git. Put nova-release.jks in the project root (or set NOVA_KEYSTORE),
    // with passwords in env vars; otherwise builds fall back to the debug key.
    val ksFile = rootProject.file(System.getenv("NOVA_KEYSTORE") ?: "nova-release.jks")
    val hasReleaseKey = ksFile.exists()
    signingConfigs {
        if (hasReleaseKey) create("release") {
            storeFile = ksFile
            storePassword = System.getenv("NOVA_KEYSTORE_PASSWORD") ?: "novafiles"
            keyAlias = System.getenv("NOVA_KEY_ALIAS") ?: "nova"
            keyPassword = System.getenv("NOVA_KEY_PASSWORD") ?: "novafiles"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (hasReleaseKey) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
        debug {
            if (hasReleaseKey) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all { it.environment("LC_ALL", "C.UTF-8"); it.environment("LANG", "C.UTF-8") }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.05.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material3:material3-window-size-class")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.datastore:datastore-preferences:1.1.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    implementation("com.google.zxing:core:3.5.3")
    // Google's QR scanner UI runs inside Play services: free, and needs no camera permission in Nova Files.
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    // Play services brings an old androidx.fragment; the activity-result APIs need 1.3+.
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation(project(":cloud"))
    implementation("androidx.work:work-runtime-ktx:2.10.5")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}
