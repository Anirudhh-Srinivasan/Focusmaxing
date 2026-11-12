import java.util.Properties
import java.net.URI
import groovy.json.JsonSlurper

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

val localConfig = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
fun config(name: String): String = providers.gradleProperty(name).orNull
    ?: providers.environmentVariable(name).orNull ?: localConfig.getProperty(name, "")
fun quoted(value: String) = "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""
val backendUrl = config("FOCUSMAXXING_BACKEND_URL").trim().trimEnd('/')
val signingNames = listOf("FOCUSMAXXING_KEYSTORE_PATH", "FOCUSMAXXING_KEYSTORE_PASSWORD", "FOCUSMAXXING_KEY_ALIAS", "FOCUSMAXXING_KEY_PASSWORD")
val signingValues = signingNames.map(::config)

android {
    namespace = "com.topdawg.focusmaxxing"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.topdawg.focusmaxxing"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0-beta.1"
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", quoted(config("FOCUSMAXXING_GOOGLE_WEB_CLIENT_ID")))
        buildConfigField("String", "BACKEND_URL", quoted(backendUrl))
        buildConfigField("boolean", "DEMO_MODE", "false")
        buildConfigField("boolean", "DEVELOPMENT_MODE", "false")
    }

    signingConfigs {
        if (signingValues.all(String::isNotBlank)) create("betaRelease") {
            storeFile = rootProject.file(signingValues[0])
            storePassword = signingValues[1]
            keyAlias = signingValues[2]
            keyPassword = signingValues[3]
        }
    }
    buildTypes {
        debug {
            buildConfigField("boolean", "DEMO_MODE", (config("FOCUSMAXXING_DEMO_MODE") == "true").toString())
            buildConfigField("boolean", "DEVELOPMENT_MODE", (config("FOCUSMAXXING_DEVELOPMENT_MODE") == "true").toString())
        }
        release {
            if (signingValues.all(String::isNotBlank)) signingConfig = signingConfigs.getByName("betaRelease")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val validateReleaseConfiguration by tasks.registering {
    doLast {
        val uri = runCatching { URI(backendUrl) }.getOrNull()
        require(uri?.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.query == null && uri.fragment == null) {
            "Release requires FOCUSMAXXING_BACKEND_URL with an HTTPS origin/base path."
        }
        val firebaseFile = file("google-services.json")
        require(firebaseFile.isFile) { "Release requires app/google-services.json for the real Firebase project." }
        val firebase = JsonSlurper().parse(firebaseFile) as Map<*, *>
        val project = firebase["project_info"] as? Map<*, *>
        require(!project?.get("project_id").toString().let { it == "null" || it.isBlank() }) { "Firebase project_id is missing." }
        val clients = firebase["client"] as? List<*> ?: emptyList<Any>()
        require(clients.filterIsInstance<Map<*, *>>().any { client ->
            val info = client["client_info"] as? Map<*, *>
            val androidInfo = info?.get("android_client_info") as? Map<*, *>
            val keys = client["api_key"] as? List<*>
            androidInfo?.get("package_name") == "com.topdawg.focusmaxxing" &&
                !info?.get("mobilesdk_app_id")?.toString().isNullOrBlank() &&
                keys.orEmpty().filterIsInstance<Map<*, *>>().any { !it["current_key"]?.toString().isNullOrBlank() }
        }) { "Firebase release configuration must contain this application ID, app ID and API key." }
        require(signingValues.none(String::isNotBlank) || signingValues.all(String::isNotBlank)) { "Supply all four FOCUSMAXXING_KEYSTORE/KEY signing values or leave all unset for unsigned release." }
        if (signingValues.all(String::isNotBlank)) require(rootProject.file(signingValues[0]).isFile) { "Configured release keystore does not exist." }
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(validateReleaseConfiguration) }

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.activity:activity-compose:1.9.3")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("androidx.navigation:navigation-compose:2.8.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.4")

    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-auth-ktx")
    implementation("com.google.firebase:firebase-firestore-ktx")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")
    implementation("androidx.credentials:credentials:1.3.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.3.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
