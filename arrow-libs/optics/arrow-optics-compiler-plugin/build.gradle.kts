plugins {
  id(libs.plugins.kotlin.multiplatform.get().pluginId)
  pluginDevKit("compiler-plugin")
  id("arrow.spotless")
  id("arrow.publish")
}

group = property("projects.group").toString()

pluginDevKit {
  // testDataLibraries { /* `register`ing conditional libraries */ }
  componentRegistrar = "arrow.optics.plugin.fir.OpticsPluginComponentRegistrar"
  commandLineProcessor = "arrow.optics.plugin.fir.OpticsCommandLineProcessor"
  generateTestsEnabled = false

  pluginId = "arrow.optics.plugin"

  cliVersions(min = "2.3.0", max = "2.5.20", org.jetbrains.kotlin.compiler.plugin.devkit.BetaAndRc.NONE)
  ideaVersions(min = "261", 271, includeRc = true, includeEap = true)
  testAgainst("2.5.20-dev-8123")

  versionHierarchy {
    splitDev(2, 3, 20)
    splitDev(2, 5, 20)
  }
}

kotlin {
  sourceSets {
    commonMain {
      kotlin.setSrcDirs(listOf("src/main/kotlin"))
    }
    commonTest {
      kotlin.setSrcDirs(listOf("src/test/kotlin"))

      dependencies {
        implementation(kotlin("test"))
        implementation(libs.kotest.assertionsCore)
        implementation(libs.classgraph)
        implementation(kotlin("serialization-compiler-plugin-embeddable"))
        implementation(libs.kotlinCompileTesting.get().toString()) {
          exclude(
            group = libs.classgraph.get().module.group,
            module = libs.classgraph.get().module.name
          )
          exclude(
            group = "org.jetbrains.kotlin",
            module = "kotlin-stdlib"
          )
        }
        runtimeOnly(projects.arrowAnnotations)
        runtimeOnly(projects.arrowOptics)
        runtimeOnly(projects.arrowCore)
      }
    }
  }

  compilerOptions { commonCompilerOptions(providers) }

  returnValueCheckerMode = org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode.Full
}

val javaToolchains  = project.extensions.getByType<JavaToolchainService>()
tasks.withType<Test>().configureEach {
  useJUnitPlatform()
  javaLauncher.set(javaToolchains.launcherFor {
    languageVersion.set(JavaLanguageVersion.of(25))
  })
  testLogging {
    setExceptionFormat("full")
    setEvents(listOf("passed", "skipped", "failed", "standardOut", "standardError"))
  }
  systemProperty("arrowVersion", project(":arrow-optics").version.toString())
}

