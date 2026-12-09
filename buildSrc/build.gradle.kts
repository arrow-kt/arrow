repositories {
  gradlePluginPortal()
  mavenCentral()
  google()
}

plugins {
  `kotlin-dsl`
}

dependencies {
  implementation(libs.gradlePlugin.kotlin.base)
  implementation(libs.gradlePlugin.kotlin.multiplatform)
  implementation(libs.gradlePlugin.android.kmp)
  implementation(libs.gradlePlugin.spotless)
  implementation(libs.gradlePlugin.animalSniffer)
  implementation(libs.gradlePlugin.kover)
  implementation(libs.gradlePlugin.dokka)
  implementation(libs.gradlePlugin.publish)
  implementation(libs.gradlePlugin.kotlin.watchdog)
  // The watchdog potentially pulls in old DevKit artifacts onto buildSrc's classpath.
  // Since buildSrc is a parent classloader of every project, they would shadow the DevKit version applied in
  // settings.gradle.kts and break it. Keep them aligned with that version.
  implementation(libs.gradlePlugin.devkit.versionResolution)
}
