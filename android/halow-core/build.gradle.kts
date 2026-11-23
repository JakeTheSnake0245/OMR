// SPDX-License-Identifier: GPL-2.0-or-later
//
// OpenMANET_Route HaLow driver core: a userspace port of the parts of Morse Micro's morse_driver
// (GPL-2.0-or-later) needed to run an MM81xx USB dongle without a kernel driver. Pure Kotlin/JVM —
// no android.* imports — so everything here is unit-testable off-device.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// No version: AGP's built-in Kotlin already put the Kotlin Gradle plugin on the classpath.
plugins { id("org.jetbrains.kotlin.jvm") }

repositories { mavenCentral() }

java {
  sourceCompatibility = JavaVersion.VERSION_17
  targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
  compilerOptions {
    jvmTarget.set(JvmTarget.JVM_17)
    allWarningsAsErrors.set(true)
  }
}

dependencies {
  testImplementation(kotlin("test"))
  testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
  testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.1.3")
}

tasks.test {
  useJUnitPlatform()
  testLogging {
    events("failed", "skipped")
    showStandardStreams = false
  }
}
