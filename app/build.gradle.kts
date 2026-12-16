import java.io.File
import java.io.FileInputStream
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// Release signing credentials are read from:
//   1. keystore.properties / signing.properties / release.properties / local.properties
//   2. Gradle project properties (-P... / gradle.properties)
//   3. JVM system properties (-D...)
//   4. environment variables (CI / publishing)
// Never fall back to the debug keystore for release builds, as Google Play
// rejects bundles signed with a debug certificate.
val keystoreProps = Properties().apply {
    listOf("keystore.properties", "signing.properties", "release.properties", "local.properties").forEach { name ->
        val f = rootProject.file(name)
        if (f.exists()) {
            FileInputStream(f).use { load(it) }
        }
    }
}

val allCandidateProps: LinkedHashMap<String, String> = linkedMapOf<String, String>().apply {
    keystoreProps.stringPropertyNames().forEach { k ->
        keystoreProps.getProperty(k)?.let { put(k, it) }
    }
    gradle.startParameter.projectProperties.forEach { (k, v) ->
        putIfAbsent(k, v)
    }
    System.getProperties().stringPropertyNames().forEach { k ->
        System.getProperty(k)?.let { putIfAbsent(k, it) }
    }
    System.getenv().forEach { (k, v) ->
        putIfAbsent(k, v)
    }
}

fun signingValue(allowBlankPassword: Boolean = false, vararg keys: String): String? {
    fun valid(v: String?): String? =
        v?.takeIf { if (allowBlankPassword) it.isNotEmpty() else it.isNotBlank() }

    for (key in keys) {
        valid(keystoreProps.getProperty(key))?.let { return it }
        valid(project.findProperty(key)?.toString())?.let { return it }
        valid(System.getProperty(key))?.let { return it }
        valid(System.getenv(key))?.let { return it }
    }
    return null
}

fun findCandidateProp(predicate: (String) -> Boolean): String? =
    allCandidateProps.entries.firstOrNull { (k, v) ->
        v.isNotEmpty() && !k.uppercase().contains("DEBUG") && predicate(k.uppercase())
    }?.value

fun resolveStoreFile(rawPath: String): File {
    var path = rawPath.trim().trim('"', '\'')
    if (path.startsWith("~/")) {
        val home = System.getProperty("user.home").orEmpty()
        if (home.isNotEmpty()) {
            path = home + path.removePrefix("~")
        }
    }
    val direct = File(path)
    if (direct.isAbsolute) return direct
    val fromRoot = rootProject.file(path)
    if (fromRoot.exists()) return fromRoot
    val fromModule = file(path)
    if (fromModule.exists()) return fromModule
    return fromRoot
}

val releaseStoreFilePath = signingValue(
    false,
    "storeFile",
    "keystoreFile",
    "keystorePath",
    "releaseStoreFile",
    "releaseKeystoreFile",
    "releaseKeystorePath",
    "RELEASE_STORE_FILE",
    "RELEASE_KEYSTORE_FILE",
    "RELEASE_KEYSTORE_PATH",
    "RELEASE_KEYSTORE",
    "KEYSTORE_FILE",
    "KEYSTORE_PATH",
    "KEYSTORE",
    "STORE_FILE",
    "STORE_PATH",
    "ANDROID_KEYSTORE_FILE",
    "ANDROID_KEYSTORE_PATH",
    "ANDROID_STORE_FILE",
    "SIGNING_KEYSTORE_FILE",
    "SIGNING_KEYSTORE_PATH",
    "SIGNING_STORE_FILE",
    "UPLOAD_KEYSTORE_FILE",
    "UPLOAD_KEYSTORE_PATH",
    "UPLOAD_STORE_FILE",
    "PLAY_KEYSTORE_FILE",
    "PLAY_KEYSTORE_PATH",
) ?: allCandidateProps.entries.firstOrNull { (k, v) ->
    val u = k.uppercase()
    v.isNotBlank() &&
        !u.contains("DEBUG") &&
        !u.contains("PASS") &&
        !u.contains("PWD") &&
        !u.contains("ALIAS") &&
        !u.contains("BASE64") &&
        (u.contains("KEYSTORE") || u.contains("STORE_FILE") || u.contains("KEY_STORE")) &&
        resolveStoreFile(v).isFile
}?.value

fun decodeBase64KeystoreIfPresent(): File? {
    val base64Content = listOf(
        rootProject.file("release.keystore.base64"),
        rootProject.file("upload.keystore.base64"),
        file("release.keystore.base64"),
    ).firstOrNull { it.isFile }?.readText()
        ?: findCandidateProp { u ->
            (u.contains("KEYSTORE") || u.contains("UPLOAD_KEY")) && u.contains("BASE64")
        }
    if (base64Content.isNullOrBlank()) return null
    val outFile = layout.buildDirectory.file("tmp/release.keystore").get().asFile
    return runCatching {
        val bytes = Base64.getMimeDecoder().decode(base64Content.trim())
        outFile.parentFile.mkdirs()
        outFile.writeBytes(bytes)
        outFile
    }.getOrNull()
}

val resolvedReleaseStoreFile: File? = releaseStoreFilePath?.let(::resolveStoreFile)?.takeIf { it.isFile }
    ?: listOf(
        rootProject.file("release.keystore"),
        rootProject.file("release.jks"),
        rootProject.file("upload.keystore"),
        rootProject.file("upload-keystore.jks"),
        rootProject.file("upload.jks"),
        rootProject.file("keystore.jks"),
        rootProject.file("keystore.keystore"),
        rootProject.file("signing.keystore"),
        file("release.keystore"),
        file("upload.keystore"),
    ).firstOrNull { it.isFile }
    ?: listOf(rootDir, projectDir).flatMap { dir ->
        dir.listFiles()?.toList().orEmpty()
    }.firstOrNull { f ->
        f.isFile &&
            !f.name.lowercase().contains("debug") &&
            (f.name.endsWith(".keystore") || f.name.endsWith(".jks"))
    }
    ?: decodeBase64KeystoreIfPresent()

fun inspectKeystore(storeFile: File, password: String): Pair<String, Boolean>? = runCatching {
    val ks = KeyStore.getInstance(storeFile, password.toCharArray())
    val alias = ks.aliases().toList().firstOrNull { ks.isKeyEntry(it) } ?: return@runCatching null
    val cert = ks.getCertificate(alias) as? X509Certificate
    val isDebugCert = cert?.subjectX500Principal?.name?.contains("Android Debug", ignoreCase = true) == true
    alias to isDebugCert
}.getOrNull()

val explicitStorePassword = signingValue(
    true,
    "storePassword",
    "keystorePassword",
    "releaseStorePassword",
    "releaseKeystorePassword",
    "RELEASE_STORE_PASSWORD",
    "RELEASE_KEYSTORE_PASSWORD",
    "RELEASE_STORE_PASS",
    "RELEASE_KEYSTORE_PASS",
    "RELEASE_PASSWORD",
    "KEYSTORE_PASSWORD",
    "KEYSTORE_PASS",
    "KEYSTORE_PWD",
    "KEYSTORE_STORE_PASSWORD",
    "STORE_PASSWORD",
    "STORE_PASS",
    "STORE_PWD",
    "KEY_STORE_PASSWORD",
    "ANDROID_KEYSTORE_PASSWORD",
    "ANDROID_STORE_PASSWORD",
    "SIGNING_KEYSTORE_PASSWORD",
    "SIGNING_STORE_PASSWORD",
    "UPLOAD_KEYSTORE_PASSWORD",
    "UPLOAD_STORE_PASSWORD",
    "PLAY_KEYSTORE_PASSWORD",
) ?: findCandidateProp { u ->
    (u.contains("STORE") || u.contains("KEYSTORE") || u.contains("SIGNING") || u.contains("UPLOAD")) &&
        (u.contains("PASSWORD") || u.contains("PASS") || u.contains("PWD")) &&
        !u.contains("KEY_PASS")
} ?: findCandidateProp { u ->
    (u.contains("RELEASE") || u.contains("KEYSTORE")) &&
        (u.contains("PASSWORD") || u.contains("PASS") || u.contains("PWD"))
}

val releaseStorePassword: String? = explicitStorePassword
    ?: resolvedReleaseStoreFile?.let { f ->
        listOf("android", "").firstOrNull { pwd ->
            val info = inspectKeystore(f, pwd)
            info != null && !info.second
        }
    }

val inspectedKeystore: Pair<String, Boolean>? =
    if (resolvedReleaseStoreFile != null && releaseStorePassword != null) {
        inspectKeystore(resolvedReleaseStoreFile, releaseStorePassword)
    } else {
        null
    }

val releaseKeyAlias: String? = signingValue(
    false,
    "keyAlias",
    "alias",
    "releaseKeyAlias",
    "keystoreAlias",
    "RELEASE_KEY_ALIAS",
    "RELEASE_KEYSTORE_ALIAS",
    "RELEASE_KEYSTORE_KEY_ALIAS",
    "RELEASE_STORE_ALIAS",
    "RELEASE_ALIAS",
    "KEY_ALIAS",
    "KEYSTORE_ALIAS",
    "KEYSTORE_KEY_ALIAS",
    "ALIAS",
    "ANDROID_KEY_ALIAS",
    "ANDROID_KEYSTORE_ALIAS",
    "ANDROID_KEYSTORE_KEY_ALIAS",
    "SIGNING_KEY_ALIAS",
    "UPLOAD_KEY_ALIAS",
    "PLAY_KEY_ALIAS",
) ?: findCandidateProp { u ->
    u.contains("ALIAS") || u.contains("KEY_NAME")
} ?: inspectedKeystore?.first

val releaseKeyPassword: String? = signingValue(
    true,
    "keyPassword",
    "releaseKeyPassword",
    "RELEASE_KEY_PASSWORD",
    "RELEASE_KEY_PASS",
    "RELEASE_KEY_PWD",
    "RELEASE_KEYSTORE_KEY_PASSWORD",
    "KEY_PASSWORD",
    "KEY_PASS",
    "KEY_PWD",
    "KEYSTORE_KEY_PASSWORD",
    "ANDROID_KEY_PASSWORD",
    "ANDROID_KEYSTORE_KEY_PASSWORD",
    "SIGNING_KEY_PASSWORD",
    "UPLOAD_KEY_PASSWORD",
    "PLAY_KEY_PASSWORD",
) ?: findCandidateProp { u ->
    u.contains("KEY") && !u.contains("STORE") && (u.contains("PASSWORD") || u.contains("PASS") || u.contains("PWD"))
} ?: releaseStorePassword

val hasReleaseSigning = resolvedReleaseStoreFile != null &&
    releaseStorePassword != null &&
    !releaseKeyAlias.isNullOrBlank() &&
    releaseKeyPassword != null &&
    inspectedKeystore?.second != true

android {
    namespace = "com.owntracks.auto"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.owntracks.auto"
        minSdk = 24
        targetSdk = 36
        versionCode = 3
        versionName = "0.0.3"
    }

    signingConfigs {
        create("debugConfig") {
            storeFile = file("${rootDir}/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        if (hasReleaseSigning) {
            maybeCreate("release").apply {
                storeFile = resolvedReleaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debugConfig")
        }
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.3")
    implementation("androidx.activity:activity-compose:1.9.0")

    // Compose
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Android Auto / Car App Library
    implementation("androidx.car.app:app:1.4.0")

    // Networking
    implementation("com.squareup.retrofit2:retrofit:2.11.0")
    implementation("com.jakewharton.retrofit:retrofit2-kotlinx-serialization-converter:1.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")
    implementation("com.squareup.okhttp3:logging-interceptor:4.12.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // DataStore (settings)
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // MapLibre (phone map)
    implementation("org.maplibre.gl:android-sdk:11.5.0")

    testImplementation("junit:junit:4.13.2")
}
