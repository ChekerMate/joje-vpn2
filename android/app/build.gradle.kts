plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("org.jetbrains.kotlin.plugin.compose") }
android {
    namespace = "ir.joje.vpn2"
    compileSdk = 34
    defaultConfig {
        applicationId = "ir.joje.vpn2"
        minSdk = 26; targetSdk = 34
        versionCode = 7; versionName = "1.6.0"
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    buildTypes { release { isMinifyEnabled = true; isShrinkResources = true; proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }; jniLibs { useLegacyPackaging = true } }
}
dependencies {
    implementation("com.wireguard.android:tunnel:1.0.20230706")
    // SSH engine (SshCore): pure-Java JSch, no transitive deps, ~720 KB jar.
    // Pinned to latest Maven Central release checked 2027-01-01.
    implementation("com.github.mwiede:jsch:2.28.10")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    val bom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(bom); androidTestImplementation(bom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    if (file("libs/libbox.aar").exists()) implementation(files("libs/libbox.aar"))
    if (file("libs/hev.aar").exists()) implementation(files("libs/hev.aar"))
}
