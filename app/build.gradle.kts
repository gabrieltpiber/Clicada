import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Properties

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
    // Opt-in release signing via CLICADA_KEYSTORE_* env vars or an untracked root keystore.properties.
    // Leaving all signing inputs unset keeps public `assembleRelease` builds unsigned.
    val releaseSigning = run {
        val propsFile = rootProject.file("keystore.properties")
        val props = Properties().apply {
            if (propsFile.isFile) propsFile.inputStream().use(::load)
        }
        fun setting(envName: String, propName: String): String? =
            System.getenv(envName)?.trim()?.takeIf(String::isNotEmpty)
                ?: props.getProperty(propName)?.trim()?.takeIf(String::isNotEmpty)

        val storePath = setting("CLICADA_KEYSTORE_PATH", "storeFile")
        val storePass = setting("CLICADA_KEYSTORE_PASSWORD", "storePassword")
        val alias = setting("CLICADA_KEY_ALIAS", "keyAlias")
        val explicitKeyPass = setting("CLICADA_KEY_PASSWORD", "keyPassword")
        val anyConfigured = propsFile.exists() ||
            listOf(storePath, storePass, alias, explicitKeyPass).any { it != null }
        if (!anyConfigured) {
            null
        } else {
            val missing = buildList {
                if (storePath == null) add("CLICADA_KEYSTORE_PATH / storeFile")
                if (storePass == null) add("CLICADA_KEYSTORE_PASSWORD / storePassword")
                if (alias == null) add("CLICADA_KEY_ALIAS / keyAlias")
            }
            if (missing.isNotEmpty()) {
                throw GradleException("Incomplete release signing config; missing: ${missing.joinToString(", ")}")
            }
            val file = rootProject.file(checkNotNull(storePath))
            if (!file.isFile) {
                throw GradleException("Release keystore not found: ${file.path}")
            }
            signingConfigs.create("release") {
                storeFile = file
                storePassword = checkNotNull(storePass)
                keyAlias = checkNotNull(alias)
                keyPassword = explicitKeyPass ?: checkNotNull(storePass)
                enableV3Signing = true
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseSigning != null) signingConfig = releaseSigning
        }
    }
    // Omit Google Play's encrypted dependency-tree block from offline open-source release binaries.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
    // Android maps the engine straight from the APK, which takes libraries that are stored uncompressed and on 16 KB
    // boundaries. BuildEngine checks the other half, their own segments.
    packaging { jniLibs { useLegacyPackaging = false } }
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

// ManifestPrivacyTest reads these as they are here, so without this it wouldn't run again after a change to them.
tasks.withType<Test>().configureEach {
    inputs.files("src/main/AndroidManifest.xml", "src/main/res/xml/data_extraction_rules.xml")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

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
        for (abi in abis.get()) {
            val built = libraries.dir(abi).get().asFile.listFiles { file -> file.extension == "so" }.orEmpty()
            if (built.isEmpty()) throw GradleException("Nothing was built for $abi.")
            built.forEach(::requireLargePages)
        }
    }

    /** Fails unless a phone with pages of 16 KB, as Android 15 allows, can load this 64-bit ELF [library]. */
    private fun requireLargePages(library: File) {
        val elf = ByteBuffer.wrap(library.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        // The magic number, then 2 for 64 bits and 1 for little-endian.
        if (elf.limit() < 64 || elf.getInt(0) != 0x464C457F || elf.getShort(4) != 0x0102.toShort()) {
            throw GradleException("$library isn't a 64-bit little-endian ELF file.")
        }
        val table = elf.getLong(0x20) // e_phoff
        val entrySize = elf.getShort(0x36).toInt() and 0xFFFF // e_phentsize
        val count = elf.getShort(0x38).toInt() and 0xFFFF // e_phnum
        if (entrySize != 56 || table < 64L || table > elf.limit().toLong() - count.toLong() * entrySize) {
            throw GradleException("$library has a damaged program header table.")
        }
        val segments = List(count) { table.toInt() + it * entrySize }
            .filter { elf.getInt(it) == 1 } // p_type is PT_LOAD
        if (segments.isEmpty()) throw GradleException("$library has nothing to load.")
        for (segment in segments) {
            val offset = elf.getLong(segment + 0x08) // p_offset
            val address = elf.getLong(segment + 0x10) // p_vaddr
            val alignment = elf.getLong(segment + 0x30) // p_align
            if (alignment.toULong() < LARGE_PAGE.toULong() ||
                (offset and (LARGE_PAGE - 1)) != (address and (LARGE_PAGE - 1))
            ) {
                val (start, target, step) = listOf(offset, address, alignment)
                    .map { it.toULong().toString(16) }
                throw GradleException(
                    "$library can't be loaded with 16 KB pages: the segment at offset 0x$start has " +
                        "address 0x$target and alignment 0x$step.",
                )
            }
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

    private companion object {
        const val LARGE_PAGE = 0x4000L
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
