plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}
val sdkOutput = layout.buildDirectory.dir("webrtc-sdk")
val prepareSdk = tasks.register<Exec>("prepareWebRtcSdk") {
    inputs.files("sdk/pin.json", "sdk/external-playout.patch", "tools/prepare_sdk.py", "tools/validate_sdk_patch.py")
    outputs.dir(sdkOutput)
    commandLine("python3", "tools/prepare_sdk.py")
}
android {
    namespace = "com.callagent.rtcmedia"
    compileSdk = 35
    defaultConfig { minSdk = 26 }
    sourceSets.getByName("main") {
        java.srcDir(sdkOutput.map { it.dir("source") })
        assets.srcDir(sdkOutput.map { it.dir("assets") })
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    // Session tests log through android.util.Log, which the unit-test android.jar only stubs.
    testOptions { unitTests.isReturnDefaultValues = true }
}
tasks.named("preBuild") { dependsOn(prepareSdk) }
dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // A local AAR must be packaged by the application, not nested in this
    // library's lint AAR. Both modules compile against the same pinned SDK.
    compileOnly(files(sdkOutput.map { it.file("external-playout.aar") }).builtBy(prepareSdk))
    implementation("androidx.annotation:annotation:1.9.1")
    // The relay settings page uses the apps' Material 3 theme; same versions as both apps.
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.14.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.json:json:20240303")
    // Plain Java parts only (IceCandidate); the native library needs a phone.
    testImplementation(files(sdkOutput.map { it.file("external-playout.aar") }).builtBy(prepareSdk))
}
