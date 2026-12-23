import javax.inject.Inject
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
}

abstract class BuildRustPanel @Inject constructor(private val commands: ExecOperations) : DefaultTask() {
  @get:Internal
  abstract val sources: DirectoryProperty

  @get:InputFiles
  @get:PathSensitive(PathSensitivity.RELATIVE)
  abstract val rustInputs: ConfigurableFileCollection

  @get:Internal
  abstract val ndk: DirectoryProperty

  @get:OutputDirectory
  abstract val libraries: DirectoryProperty

  @get:Internal
  abstract val cargoTarget: DirectoryProperty

  @TaskAction
  fun build() {
    val os = System.getProperty("os.name").lowercase()
    val host = when {
      os.startsWith("windows") -> "windows-x86_64"
      os.startsWith("mac") -> "darwin-x86_64"
      else -> "linux-x86_64"
    }
    val clang = ndk.file("toolchains/llvm/prebuilt/$host/bin/clang" + if (os.startsWith("windows")) ".exe" else "").get().asFile
    val targets = mapOf(
      "arm64-v8a" to ("aarch64-linux-android" to "aarch64-linux-android"),
      "armeabi-v7a" to ("armv7-linux-androideabi" to "armv7a-linux-androideabi"),
      "x86_64" to ("x86_64-linux-android" to "x86_64-linux-android"),
      "x86" to ("i686-linux-android" to "i686-linux-android"),
    )
    for ((abi, targetPair) in targets) {
      val (rust, platform) = targetPair
      val prefix = "CARGO_TARGET_" + rust.uppercase().replace('-', '_')
      commands.exec {
        workingDir(sources.get().asFile)
        commandLine("cargo", "build", "--locked", "--release", "--target", rust,
          "--target-dir", cargoTarget.get().asFile.absolutePath)
        environment(prefix + "_LINKER", clang.absolutePath)
        environment(prefix + "_RUSTFLAGS", "-Clink-arg=--target=${platform}31")
      }
      val out = libraries.file("$abi/libpip_panel.so").get().asFile
      out.parentFile.mkdirs()
      cargoTarget.file("$rust/release/libpip_panel.so").get().asFile.copyTo(out, overwrite = true)
    }
  }
}

abstract class CollectMoodAssets : Sync() {
  @get:OutputDirectory
  abstract val assetsDirectory: DirectoryProperty
}

android {
  namespace = "com.keypet.pip"
  compileSdk = 36
  ndkVersion = "29.0.14206865"
  defaultConfig {
    applicationId = "com.keypet.pip"
    minSdk = 31
    targetSdk = 36
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    versionCode = 11
    versionName = "1.1-rc.10"
  }

  buildTypes {
    release {
      isMinifyEnabled = false
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  buildFeatures {
    compose = true
    aidl = false
    buildConfig = false
    shaders = false
  }

  packaging {
    resources {
      excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
  }
}

val rustPanel by tasks.registering(BuildRustPanel::class) {
  sources.set(rootProject.layout.projectDirectory.dir("native-ui"))
  rustInputs.from(sources.asFileTree.matching { include("src/**", "Cargo.toml", "Cargo.lock") })
  ndk.set(androidComponents.sdkComponents.ndkDirectory)
  libraries.set(layout.buildDirectory.dir("generated/pip-jni"))
  cargoTarget.set(layout.buildDirectory.dir("cargo"))
}

val moodAssets by tasks.registering(CollectMoodAssets::class) {
  from(rootProject.file("../frontend/mood-faces")) { into("mood-faces") }
  assetsDirectory.set(layout.buildDirectory.dir("generated/pip-assets"))
  into(assetsDirectory)
}

androidComponents.onVariants { variant ->
  variant.sources.jniLibs?.addGeneratedSourceDirectory(rustPanel, BuildRustPanel::libraries)
  variant.sources.assets?.addGeneratedSourceDirectory(moodAssets, CollectMoodAssets::assetsDirectory)
}

kotlin {
  jvmToolchain(17)
}

dependencies {
  constraints {
    // CameraX pulls in AppCompat and Fragment. Activity Result requires Fragment 1.3.0 or newer.
    implementation(libs.androidx.fragment)
  }
  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  // Core Android dependencies
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)

  // Arch Components
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)

  // Compose
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  // Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)
  // Instrumented tests
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  // Local tests: jUnit, coroutines, Android runner
  testImplementation(libs.junit)

  // Instrumented tests: jUnit rules and runners
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.espresso.core)

  implementation("com.google.firebase:firebase-messaging:25.1.3")
  implementation("androidx.camera:camera-camera2:1.7.0")
  implementation("androidx.camera:camera-lifecycle:1.7.0")
  implementation("androidx.camera:camera-view:1.7.0")
}
