pluginManagement {
  repositories {
    google {
      content {
        includeGroupByRegex("com\\.android.*")
        includeGroupByRegex("com\\.google.*")
        includeGroupByRegex("androidx.*")
      }
    }
    mavenCentral()
    gradlePluginPortal()
  }
}

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    google()
    mavenCentral()
  }
}

rootProject.name = "FieldCapture"

// Pure-Kotlin modules: build and test on any JDK 17+, no Android SDK needed.
include(":core", ":quality-cli")

// Android modules need an SDK. Including them only when one is configured lets
// `./gradlew :core:test` run on a clean machine (and in CI) without the SDK.
val hasAndroidSdk =
    System.getenv("ANDROID_HOME") != null ||
        System.getenv("ANDROID_SDK_ROOT") != null ||
        file("local.properties").takeIf { it.exists() }?.readText()?.contains("sdk.dir") == true

if (hasAndroidSdk) {
  include(":glasses", ":app")
} else {
  logger.warn("FieldCapture: no Android SDK configured; building JVM modules only.")
}
