plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "io.github.herdlink.android"
    compileSdk = 35
    defaultConfig {
        applicationId = "io.github.herdlink.android"
        minSdk = 26
        targetSdk = 34
        versionCode = 5
        versionName = "0.1.0-dev.5"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging {
        resources {
            excludes += setOf("META-INF/AL2.0", "META-INF/LGPL2.1", "META-INF/DEPENDENCIES")
        }
    }
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/terminal-assets"))
}
dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.activity:activity-ktx:1.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.signal.forks:noise-java:0.1.1")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
}
val prepareTerminalAssets by tasks.registering(Copy::class) {
    val npmDir = rootProject.layout.projectDirectory.dir("node_modules/@xterm/xterm")
    from(npmDir.file("lib/xterm.js"))
    from(npmDir.file("css/xterm.css"))
    from(npmDir.file("LICENSE")) { rename { "xterm-LICENSE.txt" } }
    into(layout.buildDirectory.dir("generated/terminal-assets/terminal"))
    doFirst {
        require(npmDir.file("lib/xterm.js").asFile.exists()) {
            "Terminal dependency missing. Run npm ci --ignore-scripts in the repository root."
        }
    }
}
tasks.named("preBuild").configure { dependsOn(prepareTerminalAssets) }
