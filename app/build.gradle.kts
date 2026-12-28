plugins {
    id("com.android.application") version "8.13.2"
    id("org.jetbrains.kotlin.android") version "2.2.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.21"
    id("com.google.devtools.ksp") version "2.2.21-2.0.5"
}

android {
    namespace = "com.camapp.probe"
    compileSdk = 36
    ndkVersion = "29.0.14206865"
    defaultConfig {
        applicationId = "com.camapp.probe"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // What the engine is built for: 64-bit phones and emulators. Libraries bring native code for
        // more, and the app would install where it can't run.
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin { jvmToolchain(21) }
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

// Room describes each version of the database here. Keep them in Git, as migrations are tested against them.
ksp { arg("room.schemaLocation", "$projectDir/schemas") }

/** Builds the Rust engine. It is optimised even in a debug app, where it would be many times slower otherwise. */
abstract class BuildEngine : DefaultTask() {
    @get:Internal abstract val directory: DirectoryProperty
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val sources: ConfigurableFileCollection
    @get:Input abstract val abis: SetProperty<String>
    @get:Input abstract val minSdk: Property<Int>
    @get:Input abstract val ndkVersion: Property<String>
    @get:Internal abstract val ndk: DirectoryProperty
    @get:OutputDirectory abstract val libraries: DirectoryProperty
    @get:Inject abstract val processes: ExecOperations
    @get:Inject abstract val fileSystem: FileSystemOperations

    @TaskAction fun build() {
        // Libraries of an ABI or a name that is no longer built would still end up in the app.
        fileSystem.delete { delete(libraries) }
        compileShader("slab", "slab_direct", "-DMODE_DIRECT")
        compileShader("slab", "slab_queued", "-DMODE_QUEUED")
        compileShader("scan", "scan")
        // This one leaves its version out, as OpenGL ES has another.
        listOf("coarse", "fine", "scan").forEachIndexed { pass, name ->
            compileShader("clouds/clouds", "clouds_$name", "-std=450", "-DPASS=$pass")
        }
        processes.exec {
            workingDir(directory)
            environment("ANDROID_NDK_HOME", ndk.get().asFile.path)
            environment("CLICADA_SHADERS", temporaryDir.invariantSeparatorsPath)
            commandLine("cargo", "ndk", "--platform", minSdk.get(), "--output-dir", libraries.get().asFile.path)
            abis.get().sorted().forEach { args("--target", it) }
            args("build", "--release", "--locked", "--package", "clicada-engine-android")
        }
    }

    /** Compiles a compute shader of the grain to SPIR-V, which the engine then includes. */
    private fun compileShader(source: String, name: String, vararg options: String) {
        val compiler = ndk.get().dir("shader-tools").asFile.walk().first { it.nameWithoutExtension == "glslc" }
        val shader = directory.file("src/grain/$source.comp").get().asFile
        processes.exec {
            commandLine(compiler.path, "--target-env=vulkan1.1", "-O", "-Werror", *options)
            args(shader.path, "-o", temporaryDir.resolve("$name.spv").path)
        }
    }
}

val buildEngine = tasks.register<BuildEngine>("buildEngine") {
    directory = rootProject.layout.projectDirectory.dir("engine")
    sources.from(fileTree(directory) { include("Cargo.*", "src/**", "android/Cargo.toml", "android/src/**") })
    abis = android.defaultConfig.ndk.abiFilters
    minSdk = android.defaultConfig.minSdk
    ndkVersion = android.ndkVersion
    ndk = androidComponents.sdkComponents.ndkDirectory
}

androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(buildEngine, BuildEngine::libraries)
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.10.01"))
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.9.4")
    implementation("androidx.room:room-runtime:2.8.4")
    ksp("androidx.room:room-compiler:2.8.4")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
}
