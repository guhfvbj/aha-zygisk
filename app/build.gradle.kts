import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.RelativePath
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.bundling.Zip
import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.library)
}

val moduleId = "protohub_zygisk"
val moduleVersionName = "0.1.0"
val moduleVersionCode = 1

val zygiskTemplateDir = rootProject.file("zygisk-module")
val modulePropFile = zygiskTemplateDir.resolve("module.prop")
val moduleProp = Properties().apply {
    modulePropFile.reader(Charsets.UTF_8).use { load(it) }
}
check(
    moduleProp.getProperty("id") == moduleId
        && moduleProp.getProperty("version") == "v$moduleVersionName"
        && moduleProp.getProperty("versionCode") == moduleVersionCode.toString()
) {
    "zygisk-module/module.prop id/version/versionCode must match app/build.gradle.kts"
}

android {
    namespace = "com.protohub.zygisk"
    compileSdk = 37
    ndkVersion = "28.2.13676358"

    defaultConfig {
        minSdk = 28
        buildConfigField("String", "MODULE_ID", "\"$moduleId\"")
        buildConfigField("String", "MODULE_VERSION", "\"$moduleVersionName\"")
        consumerProguardFiles("proguard-rules.pro")

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }

        externalNativeBuild {
            cmake {
                cppFlags += listOf(
                    "-std=c++17",
                    "-fno-exceptions",
                    "-fno-rtti",
                    "-fvisibility=hidden",
                    "-fvisibility-inlines-hidden",
                    "-ffunction-sections",
                    "-fdata-sections"
                )
                arguments += listOf("-DANDROID_STL=none")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            buildConfigField("boolean", "VERBOSE_LOGS", "true")
        }
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            buildConfigField("boolean", "VERBOSE_LOGS", "false")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        buildConfig = true
        resValues = false
    }

    androidResources {
        enable = false
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    compileOnly(libs.androidx.annotation)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}

fun resolveAndroidSdkDir(): File {
    val localPropsFile = rootProject.file("local.properties")
    if (localPropsFile.isFile) {
        val props = Properties()
        localPropsFile.reader(Charsets.UTF_8).use { props.load(it) }
        val fromLocal = props.getProperty("sdk.dir")?.trim()
        if (!fromLocal.isNullOrEmpty()) {
            return File(fromLocal)
        }
    }
    for (envKey in listOf("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
        val fromEnv = System.getenv(envKey)?.trim()
        if (!fromEnv.isNullOrEmpty()) {
            return File(fromEnv)
        }
    }
    error(
        "Unable to resolve Android SDK directory: set sdk.dir in local.properties " +
            "or export ANDROID_HOME / ANDROID_SDK_ROOT"
    )
}

fun resolveAndroidJarPath(compileSdk: Any?): File {
    val platformsDir = File(resolveAndroidSdkDir(), "platforms")
    val sdk = compileSdk?.toString()?.trim().orEmpty()
    val exact = File(platformsDir, "android-$sdk/android.jar")
    if (exact.isFile) return exact
    val fallback = platformsDir.listFiles()
        ?.filter { it.isDirectory && it.name.startsWith("android-$sdk") }
        ?.sortedByDescending { it.name }
        ?.map { File(it, "android.jar") }
        ?.firstOrNull { it.isFile }
    return fallback ?: exact
}

fun findLatestBuildToolsD8(): File {
    val sdkDir = resolveAndroidSdkDir()
    val btRoot = File(sdkDir, "build-tools")
    val launcherNames = listOf("d8", "d8.bat", "d8.cmd")
    val latest = btRoot.listFiles()
        ?.filter { dir -> dir.isDirectory && launcherNames.any { File(dir, it).isFile } }
        ?.maxByOrNull { it.name }
        ?: error("Android SDK build-tools d8 not found under ${btRoot.absolutePath}")
    return launcherNames.firstNotNullOfOrNull { name ->
        File(latest, name).takeIf { it.isFile }
    } ?: File(latest, "d8")
}

fun registerZygiskZipTask(variant: String) {
    val cap = variant.replaceFirstChar { it.uppercase() }
    val dexOutDir = layout.buildDirectory.dir("intermediates/zygisk_dex/$variant")
    val outDir = layout.buildDirectory.dir("outputs/zygisk")

    val dexTask = tasks.register<Exec>("compileZygiskDex$cap") {
        group = "build"
        description = "Compiles standalone single classes.dex ($variant) directly from library bytecode without building any APK."
        dependsOn("bundleLibRuntimeToJar$cap")

        val jarFile = layout.buildDirectory.file("intermediates/runtime_library_classes_jar/$variant/bundleLibRuntimeToJar$cap/classes.jar")
        inputs.file(jarFile)
        outputs.dir(dexOutDir)

        doFirst {
            val out = dexOutDir.get().asFile
            out.deleteRecursively()
            out.mkdirs()
            val d8Bin = findLatestBuildToolsD8()
            val androidJar = resolveAndroidJarPath(android.compileSdk)
            val args = mutableListOf(
                d8Bin.absolutePath,
                if (variant == "release") "--release" else "--debug",
                "--min-api", "28",
                "--lib", androidJar.absolutePath,
                "--output", out.absolutePath,
                jarFile.get().asFile.absolutePath
            )
            commandLine(args)
        }
    }

    tasks.register<Zip>("assembleZygisk$cap") {
        group = "build"
        description = "Packages standalone flashable Zygisk module ZIP ($variant) directly from DEX + native .so (zero APK)."
        dependsOn(dexTask, "externalNativeBuild$cap")

        archiveFileName.set("protohub-zygisk-v$moduleVersionName-$variant.zip")
        destinationDirectory.set(outDir)
        duplicatesStrategy = DuplicatesStrategy.FAIL
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true

        // AGP names CMake intermediate directories by CXX build type:
        // debug -> intermediates/cxx/Debug, release -> intermediates/cxx/RelWithDebInfo.
        val cxxBuildType = if (variant == "release") "RelWithDebInfo" else "Debug"
        val nativeLibsDir = layout.buildDirectory.dir("intermediates/cxx/$cxxBuildType")

        doFirst {
            val dex = dexOutDir.get().file("classes.dex").asFile
            check(dex.isFile) { "Missing single classes.dex: ${dex.absolutePath}" }
            check(!dexOutDir.get().file("classes2.dex").asFile.exists()) {
                "Unexpected multi-dex classes2.dex; single classes.dex required"
            }
            val scopeFile = zygiskTemplateDir.resolve("scope.conf")
            check(scopeFile.isFile) { "Missing zygisk-module/scope.conf: ${scopeFile.absolutePath}" }

            val nativeRoot = nativeLibsDir.get().asFile
            val soFiles = if (nativeRoot.isDirectory) {
                nativeRoot.walkTopDown().filter { it.isFile }.toList()
            } else {
                emptyList()
            }
            for (abi in listOf("arm64-v8a", "armeabi-v7a")) {
                val hit = soFiles.firstOrNull {
                    it.path.replace('\\', '/').endsWith("/obj/$abi/libprotohub_zygisk.so")
                }
                check(hit != null) {
                    "Missing native libprotohub_zygisk.so for $abi under ${nativeRoot.absolutePath}"
                }
            }
        }

        from(zygiskTemplateDir) {
            include("module.prop", "customize.sh", "action.sh", "scope.conf", "META-INF/**")
            filesMatching(
                listOf("customize.sh", "action.sh", "META-INF/com/google/android/update-binary")
            ) {
                permissions {
                    unix("rwxr-xr-x")
                }
            }
        }

        from(dexOutDir) {
            include("classes.dex")
            into("dex")
        }

        from(nativeLibsDir) {
            include("**/obj/arm64-v8a/libprotohub_zygisk.so", "**/obj/armeabi-v7a/libprotohub_zygisk.so")
            eachFile {
                relativePath = when {
                    relativePath.pathString.endsWith("/arm64-v8a/libprotohub_zygisk.so") ->
                        RelativePath(true, "zygisk", "arm64-v8a.so")
                    relativePath.pathString.endsWith("/armeabi-v7a/libprotohub_zygisk.so") ->
                        RelativePath(true, "zygisk", "armeabi-v7a.so")
                    else -> relativePath
                }
            }
            includeEmptyDirs = false
        }
    }
}

registerZygiskZipTask("debug")
registerZygiskZipTask("release")
