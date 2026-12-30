import java.net.URI
import java.util.Properties

plugins {
    id("com.android.application") version "9.1.1"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.21"
    id("org.jetbrains.kotlin.plugin.serialization") version "2.2.21"
    id("com.google.devtools.ksp") version "2.3.9"
}

val propertiesFile = file(
    providers.environmentVariable("NEROOPS_SIGNING_PROPERTIES")
        .orElse(System.getProperty("user.home") + "/.config/neroops/android-signing.properties")
        .get()
)
val signing = Properties().apply {
    if (propertiesFile.isFile) propertiesFile.inputStream().use { load(it) }
}

val configuredServerAddress = providers
    .fileContents(rootProject.layout.projectDirectory.file("neroops.local.properties"))
    .asText
    .orElse("")
    .map { content ->
        val settings = Properties().apply { load(content.reader()) }
        val address = settings.getProperty("server.address", "").trim()
        if (address.isEmpty()) return@map ""
        val uri = runCatching { URI(address) }.getOrNull()
        val host = uri?.host.orEmpty()
        val canonicalHost = if (host.matches(Regex("[0-9.]+"))) {
            val octets = host.split('.')
            octets.size == 4 && octets.all { octet ->
                val value = octet.toIntOrNull()
                value != null && value in 0..255 && value.toString() == octet
            }
        } else host.isNotEmpty()
        require(
            uri != null && uri.scheme.equals("https", ignoreCase = true) && canonicalHost &&
                uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                !uri.rawAuthority.endsWith(":") &&
                uri.rawPath.orEmpty() in setOf("", "/") && (uri.port == -1 || uri.port in 1..65535)
        ) {
            "server.address in neroops.local.properties must be an HTTPS origin."
        }
        uri.toASCIIString().trimEnd('/')
    }
    .get()
val standDir = providers.environmentVariable("NEROOPS_STAND_DIR").orNull

android {
    namespace = "ru.neroops"
    testBuildType = providers.gradleProperty("testedVariant").orElse("debug").get()
    compileSdk = 37
    // The owner installs the APK directly. Omit the optional Play SDK report
    // so repeat builds with the same inputs and signer are byte-identical.
    dependenciesInfo { includeInApk = false }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "ru.neroops"
        minSdk = 26
        targetSdk = 37
        versionCode = providers.gradleProperty("releaseCode").orNull?.toInt() ?: 11
        versionName = providers.gradleProperty("releaseName").orNull ?: "1.1.0"
        buildConfigField("String", "SERVER_ADDRESS", "\"$configuredServerAddress\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs {
        if (signing.isNotEmpty()) {
            create("owner") {
                storeFile = file(signing.getProperty("storeFile"))
                storePassword = signing.getProperty("storePassword")
                keyAlias = signing.getProperty("keyAlias")
                keyPassword = signing.getProperty("keyPassword")
            }
        }
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            if (standDir != null) buildConfigField("String", "SERVER_ADDRESS", "\"https://127.0.0.1:18443\"")
        }
        release {
            signingConfig = signingConfigs.findByName("owner")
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
    sourceSets {
        getByName("test").resources.directories.add("../../tests/fixtures/android")
        getByName("androidTest").assets.directories.add("schemas")
        getByName("androidTest").assets.directories.add("../../tests/fixtures/android")
        standDir?.let { stand ->
            getByName("debug").res.directories.add("$stand/res")
            getByName("androidTest").assets.directories.add("$stand/test-assets")
        }
    }
    packaging.resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/LICENSE.md", "META-INF/LICENSE-notice.md")
    lint { abortOnError = true }
}

tasks.matching { it.name == "generateReleaseBuildConfig" }.configureEach {
    doFirst {
        require(configuredServerAddress.isNotEmpty()) {
            "Set server.address in android/neroops.local.properties before building a release."
        }
    }
}

ksp { arg("room.schemaLocation", file("schemas").absolutePath) }

// A newly generated migration schema must already exist when Gradle
// snapshots the instrumentation assets, even on its very first build.
tasks.matching { it.name == "mergeDebugAndroidTestAssets" || it.name == "mergeReleaseAndroidTestAssets" }
    .configureEach {
        val variant = name.removePrefix("merge").removeSuffix("AndroidTestAssets")
        dependsOn("ksp${variant}Kotlin")
    }

dependencies {
    val compose = platform("androidx.compose:compose-bom:2025.10.01")
    implementation(compose)
    androidTestImplementation(compose)
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("net.zetetic:sqlcipher-android:4.22.0@aar")
    implementation("com.google.crypto.tink:tink-android:1.24.0")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("androidx.room:room-runtime:2.8.4")
    implementation("androidx.room:room-ktx:2.8.4")
    ksp("androidx.room:room-compiler:2.8.4")
    implementation("androidx.work:work-runtime-ktx:2.10.5")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.retrofit2:retrofit:3.0.0")
    implementation("com.squareup.retrofit2:converter-kotlinx-serialization:3.0.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    // 3.7 reflects InputManager.getInstance(), removed on API 37.
    androidTestImplementation("androidx.test.espresso:espresso-core:3.8.0-alpha04")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.room:room-testing:2.8.4")
    androidTestImplementation("androidx.work:work-testing:2.10.5")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
