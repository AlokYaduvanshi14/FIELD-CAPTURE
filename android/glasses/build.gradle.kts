// The only module that imports com.meta.wearable.*. It adapts DAT 1.1.0 (real glasses or Mock
// Device Kit) to the SDK-free GlassesDevice port in :core.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  alias(libs.plugins.android.library)
  alias(libs.plugins.kotlin.android)
}

android {
  namespace = "com.fieldcapture.glasses"
  compileSdk = 36
  defaultConfig { minSdk = 31 }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }

dependencies {
  api(project(":core"))
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.androidx.activity)
  implementation(libs.androidx.exifinterface)
  implementation(libs.mwdat.core)
  implementation(libs.mwdat.camera)
  // Mock Device Kit ships as a normal dependency (not test-only) so the app's debug panel can
  // drive simulated glasses at runtime.
  implementation(libs.mwdat.mockdevice)
}
