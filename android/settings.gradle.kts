pluginManagement {
  repositories {
    google()
    mavenCentral()
    gradlePluginPortal()
  }
}

plugins { id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0" }

rootProject.name = "android"

// OpenMANET_Route: userspace HaLow (Morse Micro MM81xx) driver core.
include(":halow-core")
