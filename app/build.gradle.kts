import java.util.Properties

plugins { id("com.android.application"); id("org.jetbrains.kotlin.plugin.compose") }
val signingFile = rootProject.file("signing.properties")
val signing = Properties().apply { if (signingFile.exists()) signingFile.inputStream().use { load(it) } }
fun signingValue(key: String, env: String): String? = System.getenv(env) ?: signing.getProperty(key)
val privateOptions = Properties().apply {
    val source = rootProject.file("private-build.properties")
    if (source.exists()) source.inputStream().use { load(it) }
}
val accessSalt = System.getenv("BUILD_ACCESS_SALT") ?: privateOptions.getProperty("accessSalt")
val accessDigest = System.getenv("BUILD_ACCESS_DIGEST") ?: privateOptions.getProperty("accessDigest")
val debugAccessSalt = System.getenv("BUILD_DEBUG_ACCESS_SALT") ?: privateOptions.getProperty("debugAccessSalt").orEmpty()
val debugAccessDigest = System.getenv("BUILD_DEBUG_ACCESS_DIGEST") ?: privateOptions.getProperty("debugAccessDigest").orEmpty()
require(!accessSalt.isNullOrBlank() && !accessDigest.isNullOrBlank()) { "Required build inputs are not configured" }
require(accessSalt.matches(Regex("[A-Za-z0-9+/=]+")) && accessDigest.matches(Regex("[A-Za-z0-9+/=]+"))) { "Invalid build input encoding" }
require(debugAccessSalt.isEmpty() == debugAccessDigest.isEmpty() &&
    listOf(debugAccessSalt, debugAccessDigest).all { it.matches(Regex("[A-Za-z0-9+/=]*")) }) { "Invalid debug access build inputs" }
val releaseStore = signingValue("storeFile", "SIGNING_STORE_FILE")
val testVersion = providers.gradleProperty("lighttapTestVersion").orNull
val previewVersion = providers.gradleProperty("lighttapPreviewVersion").orNull
if (previewVersion != null) {
    require(previewVersion.matches(Regex("\\d+\\.\\d+\\.\\d+-preview\\.\\d+"))) { "Invalid preview version" }
    require(releaseStore != null) { "Preview APKs require local release signing" }
}
android {
    namespace = "cn.lighttap.app"
    compileSdk = 36
    defaultConfig { applicationId = "cn.lighttap.app"; minSdk = 26; targetSdk = 36; versionCode = 51; versionName = "1.2.36"; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
    signingConfigs {
        if (releaseStore != null) create("personal") {
            storeFile = rootProject.file(releaseStore)
            storePassword = signingValue("storePassword", "SIGNING_STORE_PASSWORD")
            keyAlias = signingValue("keyAlias", "SIGNING_KEY_ALIAS")
            keyPassword = signingValue("keyPassword", "SIGNING_KEY_PASSWORD")
        }
    }
    buildTypes {
        if (testVersion != null) getByName("debug") {
            applicationIdSuffix = ".test"
            resValue("string", "app_name", "轻点测试版")
            resValue("string", "accessibility_service_name", "轻点测试版 · 点击服务")
        }
        release {
            isMinifyEnabled = false
            if (releaseStore != null) signingConfig = signingConfigs.getByName("personal")
        }
        if (previewVersion != null) create("preview") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            applicationIdSuffix = ".preview"
            resValue("string", "app_name", "轻点预览版")
            resValue("string", "accessibility_service_name", "轻点预览版 · 点击服务")
        }
    }
    defaultConfig { ndk { abiFilters += listOf("arm64-v8a") } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    buildFeatures { compose = true; buildConfig = true; resValues = testVersion != null || previewVersion != null }
    defaultConfig {
        buildConfigField("String", "ACCESS_SALT", "\"${accessSalt}\"")
        buildConfigField("String", "ACCESS_DIGEST", "\"${accessDigest}\"")
        buildConfigField("String", "DEBUG_ACCESS_SALT", "\"${debugAccessSalt}\"")
        buildConfigField("String", "DEBUG_ACCESS_DIGEST", "\"${debugAccessDigest}\"")
    }
    testOptions { unitTests.isReturnDefaultValues = true }
    testBuildType = "release"
    lint { abortOnError = true }
}
androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        testVersion?.let { version -> variant.outputs.forEach { it.versionName.set(version) } }
    }
    if (previewVersion != null) {
        onVariants(selector().withBuildType("release")) { variant -> variant.outputs.forEach { it.versionName.set(previewVersion) } }
        onVariants(selector().withBuildType("preview")) { variant -> variant.outputs.forEach { it.versionName.set(previewVersion) } }
    }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.31.1")
    implementation("org.opencv:opencv:4.13.0")
    implementation(platform("androidx.compose:compose-bom:2025.08.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.2")
    implementation("androidx.datastore:datastore-preferences:1.1.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    debugImplementation("androidx.compose.ui:ui-tooling")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("org.json:json:20250517")
}
