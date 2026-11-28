// Runs the exact on-device quality metrics (:core) over a folder of images on a laptop, so
// thresholds are fitted with the code that ships. Used by eval/calibrate_quality.py.
//   ./gradlew :quality-cli:run --args="<images dir> <out.csv> [thresholds.json]"
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  alias(libs.plugins.kotlin.jvm)
  application
}

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }

application { mainClass.set("com.fieldcapture.qualitycli.MainKt") }

dependencies { implementation(project(":core")) }

tasks.named<JavaExec>("run") { workingDir = rootProject.projectDir.parentFile }
