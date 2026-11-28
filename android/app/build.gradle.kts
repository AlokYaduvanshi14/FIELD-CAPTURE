import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.android)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.ksp)
  alias(libs.plugins.kotlin.serialization)
}

val localProperties =
    Properties().apply {
      rootDir.resolve("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
    }

android {
  namespace = "com.fieldcapture.app"
  compileSdk = 36

  buildFeatures {
    buildConfig = true
    compose = true
  }

  defaultConfig {
    applicationId = "com.fieldcapture.app"
    minSdk = 31 // Android 12: on-device SpeechRecognizer; matches Meta's DAT samples
    targetSdk = 36
    versionCode = 1
    versionName = "0.1.0"
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

    // DAT registration. "0"/"0" is Developer Mode (real glasses with Developer Mode on in the
    // Meta AI app). Mock Device Kit ignores both. Production IDs come from Wearables Developer
    // Center and belong in local.properties, never in git.
    // Open issue (docs/sdk_findings.md): DAT logs "Failed to read metadata from manifest" for the
    // Developer Mode value "0", both as a literal (stored as an Integer in the meta-data Bundle)
    // and as this string resource. Mock Device Kit is unaffected; verify on real glasses.
    resValue("string", "mwdat_application_id", localProperties.getProperty("mwdat_application_id", "0"))
    resValue("string", "mwdat_client_token", localProperties.getProperty("mwdat_client_token", "0"))

    // Back office. Default works over USB with `adb reverse tcp:8000 tcp:8000`; for Wi-Fi set
    // backend_url=http://<laptop-ip>:8000 in local.properties. Editable in the Diagnostics screen.
    buildConfigField("String", "BACKEND_URL", "\"${localProperties.getProperty("backend_url", "http://127.0.0.1:8000")}\"")
    buildConfigField("String", "BACKEND_TOKEN", "\"${localProperties.getProperty("backend_token", "dev-token")}\"")

    // true: drive Mock Device Kit glasses (phone camera as the glasses feed).
    buildConfigField(
        "boolean",
        "USE_MOCK_GLASSES",
        localProperties.getProperty("use_mock_glasses", "true"),
    )
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
  // Repo-level config (fitted quality thresholds, line-item catalogue) ships inside the APK, so
  // the phone runs exactly the thresholds the eval report describes.
  sourceSets["main"].assets.srcDirs("src/main/assets", "../../config")
}

kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }

// Exported Room schemas are committed so migrations can be reviewed and tested.
ksp { arg("room.schemaLocation", "$projectDir/schemas") }

dependencies {
  implementation(project(":glasses"))
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.androidx.activity.compose)
  implementation(platform(libs.androidx.compose.bom))
  implementation(libs.androidx.material3)
  implementation(libs.androidx.material.icons.extended)
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(libs.room.runtime)
  implementation(libs.room.ktx)
  ksp(libs.room.compiler)
  implementation(libs.okhttp)
  implementation(libs.work.runtime)
  implementation(libs.kotlinx.serialization.json)

  testImplementation(libs.junit)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.rules)
  androidTestImplementation(libs.okhttp.mockwebserver)
}
