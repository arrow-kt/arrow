plugins {
  id(libs.plugins.kotlin.jvm.get().pluginId)
  id("arrow.kotlin")
}

kotlin {
  explicitApi = null
}

dependencies {
  implementation(libs.ksp)

  testImplementation(kotlin("test"))
  testImplementation(libs.kotest.assertionsCore)
  testImplementation(libs.classgraph)
  testImplementation(libs.kotlinCompileTesting) {
    exclude(
      group = libs.classgraph.get().module.group,
      module = libs.classgraph.get().module.name
    )
    exclude(
      group = "org.jetbrains.kotlin",
      module = "kotlin-stdlib"
    )
  }
  // force the dependencies of libs.kotlinCompileTestingKsp
  // to be the same version as libs.ksp
  testImplementation(libs.kspSymbolProcessing)
  testImplementation(libs.kspSymbolProcessingAA)
  testImplementation(libs.kotlinCompileTestingKsp)
  testRuntimeOnly(projects.arrowOpticsKspPlugin)
  testRuntimeOnly(projects.arrowAnnotations)
  testRuntimeOnly(projects.arrowCore)
  testRuntimeOnly(projects.arrowOptics)
}

tasks.withType<Test>().configureEach {
  maxParallelForks = 1
  useJUnitPlatform()
}

// REQUIRED TO RUN TESTS CORRECTLY
// The tests run the Kotlin compiler in-process. Kover's coverage agent instruments
// compiler classes such as KtNodeTypes and injects a synthetic `boolean[]` field.
// The compiler's PsiTokenUtilsKt reflects over every field of KtNodeTypes and casts
// each one to IElementType, so the injected field makes it fail with a ClassCastException.
kover {
  currentProject {
    instrumentation {
      disabledForTestTasks.add("test")
    }
  }
}
