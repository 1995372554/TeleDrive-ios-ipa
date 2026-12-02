import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    android {
        namespace = "com.drdisagree.teledrive.shared"
        compileSdk = 37
        minSdk = 26
    }

    jvm("desktop")

    // Apple targets. The iOS shell is SwiftUI, so this module produces an engine framework only:
    // no Compose UI is compiled for Apple.
    val appleTargets = listOf(iosArm64(), iosSimulatorArm64(), iosX64())

    sourceSets {
        commonMain {
            dependencies {
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.kotlinx.serialization.json)
                implementation(project.dependencies.platform(libs.koin.bom))
                implementation(libs.koin.core)
                api(libs.androidx.paging.common)
                api(libs.androidx.room.runtime)
                api(libs.androidx.room.paging)
                api(libs.androidx.sqlite.bundled)
                api(libs.androidx.datastore.preferences.core)
            }
        }
        val jvmCommonMain = create("jvmCommonMain") {
            dependsOn(commonMain.get())
        }
        val jvmCommonTest = create("jvmCommonTest") {
            dependsOn(commonTest.get())
        }
        named("androidMain") {
            dependsOn(jvmCommonMain)
        }
        named("desktopMain") {
            dependsOn(jvmCommonMain)
            dependencies {
                implementation(libs.tdlight.java)
                // Pick the native for the host so cross-platform packages do not
                // carry a second, unused native set (Windows: Linux natives, and
                // vice versa). TDLight loads the matching library at runtime.
                // TDLight publishes macos_arm64 only, so Intel Macs have no build.
                val hostOs = System.getProperty("os.name").lowercase()
                val nativesClassifier = when {
                    hostOs.contains("win") -> "windows_amd64"
                    hostOs.contains("mac") -> "macos_arm64"
                    else -> "linux_amd64_gnu_ssl3"
                }
                implementation("it.tdlight:tdlight-natives:${libs.versions.tdlightNatives.get()}:$nativesClassifier")
            }
        }
        named("desktopTest") {
            dependsOn(jvmCommonTest)
            dependencies {
                implementation(libs.junit)
            }
        }

        // iosMain is declared by hand: gradle.properties sets
        // kotlin.mpp.applyDefaultHierarchyTemplate=false, so no appleMain/iosMain is generated.
        // It deliberately depends on commonMain only; jvmCommonMain is JVM code and is not
        // visible to Apple targets.
        create("iosMain") {
            dependsOn(commonMain.get())
        }
        appleTargets.forEach { target ->
            getByName("${target.name}Main").dependsOn(getByName("iosMain"))
        }
    }
}

// ---------------------------------------------------------------------------------------------
// tdjson C interface
//
// The Apple transport binds to TDLib's C API. Including the real headers needs the whole TDLib
// source tree, so the def file declares the five functions the engine uses and Gradle points the
// cinterop at whatever TDLib build output the platform provides:
//
//   -PtdjsonRoot=/path/to/tdjson    (CI sets this to the build output)
//   defaults to <repo>/native/tdjson, which is where the build script installs the library.
// ---------------------------------------------------------------------------------------------
val tdjsonRoot: File = providers.gradleProperty("tdjsonRoot")
    .map { rootProject.file(it) }
    .getOrElse(rootProject.file("native/tdjson"))

kotlin.targets.withType(KotlinNativeTarget::class.java).configureEach {
    if (!name.startsWith("ios")) return@configureEach

    binaries.framework {
        baseName = "Shared"
        // Static avoids shipping a dylib and sidesteps embedding and signing a dynamic framework.
        isStatic = true
    }

    compilations.getByName("main").cinterops.create("tdjson") {
        defFile(project.layout.projectDirectory.file("src/nativeInterop/tdjson.def"))
        val includeDir = tdjsonRoot.resolve("include")
        if (includeDir.isDirectory) {
            includeDirs(includeDir)
        } else {
            // Without the real headers the def file's own declarations are used; the linker still
            // needs libtdjson.a under native/tdjson/lib at link time.
            logger.lifecycle("tdjson headers not found at $includeDir; relying on tdjson.def")
        }

        // The cinterop only teaches the compiler the prototypes. The archive itself still has to
        // be named at link time, and nothing else would add it: the shared framework is static, so
        // the Xcode project never contributes a link line of its own. The path is absolute because
        // the linker does not run with the repository as its working directory.
        linkerOpts("-L" + tdjsonRoot.resolve("lib").absolutePath, "-ltdjson")
    }

    // TDLib's objects need these system libraries, and Kotlin/Native does not supply them.
    binaries.all {
        linkerOpts("-lz", "-lresolv", "-lc++")
    }
}

room {
    schemaDirectory("$projectDir/schemas")
}

dependencies {
    add("kspAndroid", libs.androidx.room.compiler)
    add("kspDesktop", libs.androidx.room.compiler)
    // Room generates TeleDriveDatabaseConstructor's actual per Apple target from the same schema.
    add("kspIosArm64", libs.androidx.room.compiler)
    add("kspIosSimulatorArm64", libs.androidx.room.compiler)
    add("kspIosX64", libs.androidx.room.compiler)
}
