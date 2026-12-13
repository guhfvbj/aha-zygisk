import com.android.build.api.artifact.SingleArtifact
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.file.RelativePath
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.bundling.Zip
import java.util.Properties

plugins {
    alias(libs.plugins.android.library)
}

val moduleId = "protohub_zygisk"
val moduleVersionName = "0.2.0"
val moduleVersionCode = 2
val supportedAbis = listOf("arm64-v8a", "armeabi-v7a")
val androidApi = 37
val minAndroidApi = 28
val maxDexBytes = 16L * 1024 * 1024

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
    compileSdk = androidApi
    ndkVersion = providers.gradleProperty("protohub.ndkVersion").orElse("28.2.13676358").get()

    defaultConfig {
        minSdk = minAndroidApi
        buildConfigField("String", "MODULE_ID", "\"$moduleId\"")
        buildConfigField("String", "MODULE_VERSION", "\"$moduleVersionName\"")

        ndk {
            abiFilters += supportedAbis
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
    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}

// The AAR is the variant's published set of Java and native artifacts.
// No task name or CMake intermediate hash is part of the packaging contract.
androidComponents {
    val sdkDirectory = sdkComponents.sdkDirectory
    onVariants(selector().all()) { variant ->
        val variantName = variant.name
        val cap = variantName.replaceFirstChar { it.uppercase() }
        val aar = variant.artifacts.get(SingleArtifact.AAR)
        val inputsDir = layout.buildDirectory.dir("intermediates/zygisk_inputs/$variantName")
        val dexDir = layout.buildDirectory.dir("intermediates/zygisk_dex/$variantName")
        val classesJar = inputsDir.map { it.file("classes.jar") }
        val toolsVersion = android.buildToolsVersion

        // Support both exact build-tools/<toolsVersion>/lib/d8.jar and latest installed build-tools fallback.
        val d8Jar = sdkDirectory.map { sdkDir ->
            val exact = sdkDir.file("build-tools/$toolsVersion/lib/d8.jar")
            if (exact.asFile.isFile) {
                exact
            } else {
                val btRoot = sdkDir.dir("build-tools").asFile
                val fallback = btRoot.listFiles()
                    ?.filter { it.isDirectory && it.resolve("lib/d8.jar").isFile }
                    ?.maxByOrNull { it.name }
                if (fallback != null) {
                    sdkDir.file("build-tools/${fallback.name}/lib/d8.jar")
                } else {
                    exact
                }
            }
        }

        // Support both legacy platforms/android-37/android.jar and new SDK platforms/android-37.0/android.jar layouts.
        val androidJar = sdkDirectory.map { sdkDir ->
            val exact = sdkDir.file("platforms/android-$androidApi/android.jar")
            if (exact.asFile.isFile) {
                exact
            } else {
                val platformsRoot = sdkDir.dir("platforms").asFile
                val fallback = platformsRoot.listFiles()
                    ?.filter { it.isDirectory && it.name.startsWith("android-$androidApi") && it.resolve("android.jar").isFile }
                    ?.sortedByDescending { it.name }
                    ?.firstOrNull()
                if (fallback != null) {
                    sdkDir.file("platforms/${fallback.name}/android.jar")
                } else {
                    exact
                }
            }
        }

        val extract = tasks.register<Sync>("extractZygiskInputs$cap") {
            inputs.file(aar)
            from(aar.map { zipTree(it.asFile) }) {
                include("classes.jar")
                for (abi in supportedAbis) include("jni/$abi/libprotohub_zygisk.so")
            }
            into(inputsDir)
            duplicatesStrategy = DuplicatesStrategy.FAIL
            includeEmptyDirs = false
        }

        val dex = tasks.register<JavaExec>("compileZygiskDex$cap") {
            group = "build"
            description = "Produces one DEX for the $variantName Zygisk payload."
            dependsOn(extract)
            mainClass.set("com.android.tools.r8.D8")
            classpath = files(d8Jar)
            inputs.file(classesJar)
            inputs.file(androidJar)
            inputs.property("minApi", minAndroidApi)
            outputs.dir(dexDir)
            doFirst {
                val out = dexDir.get().asFile
                check(!out.exists() || out.deleteRecursively()) { "Cannot clear $out" }
                check(out.mkdirs()) { "Cannot create $out" }
                val androidJarFile = androidJar.get().asFile
                check(androidJarFile.isFile) { "Missing android.jar: ${androidJarFile.absolutePath}" }
                setArgs(listOf(
                    if (variantName == "release") "--release" else "--debug",
                    "--min-api", minAndroidApi.toString(),
                    "--lib", androidJarFile.absolutePath,
                    "--output", out.absolutePath,
                    classesJar.get().asFile.absolutePath
                ))
            }
        }

        tasks.register<Zip>("assembleZygisk$cap") {
            group = "build"
            description = "Packages the $variantName Zygisk module without an APK."
            dependsOn(dex, extract)
            archiveFileName.set("protohub-zygisk-v$moduleVersionName-$variantName.zip")
            destinationDirectory.set(layout.buildDirectory.dir("outputs/zygisk"))
            duplicatesStrategy = DuplicatesStrategy.FAIL
            isPreserveFileTimestamps = false
            isReproducibleFileOrder = true
            includeEmptyDirs = false

            doFirst {
                val dexFile = dexDir.get().file("classes.dex").asFile
                check(dexFile.isFile && dexFile.length() in 8L..maxDexBytes) {
                    "Missing or invalid DEX size: $dexFile"
                }
                check(dexDir.get().asFile.listFiles()?.count { it.extension == "dex" } == 1) {
                    "A single classes.dex is required"
                }
                for (abi in supportedAbis) {
                    val so = inputsDir.get().file("jni/$abi/libprotohub_zygisk.so").asFile
                    check(so.isFile && so.length() > 0) { "Missing native library: $so" }
                }
                val scope = zygiskTemplateDir.resolve("scope.conf")
                check(scope.isFile && scope.readLines().all { it.substringBefore('#').isBlank() }) {
                    "The packaged process scope must be empty"
                }
                val webuiScript = zygiskTemplateDir.resolve("webui.sh")
                check(webuiScript.isFile && webuiScript.length() > 0L) {
                    "Missing or empty webui.sh: $webuiScript"
                }
                val webrootIndex = zygiskTemplateDir.resolve("webroot/index.html")
                check(webrootIndex.isFile && webrootIndex.length() > 0L) {
                    "Missing or empty webroot/index.html: $webrootIndex"
                }
            }
            from(zygiskTemplateDir) {
                include("module.prop", "customize.sh", "action.sh", "webui.sh", "scope.conf", "webroot/**", "META-INF/**")
                filesMatching(listOf("customize.sh", "action.sh", "webui.sh", "META-INF/com/google/android/update-binary")) {
                    permissions { unix("rwxr-xr-x") }
                }
                filesMatching("webroot/**") {
                    permissions { unix("rw-r--r--") }
                }
            }
            from(dexDir) {
                include("classes.dex")
                into("dex")
            }
            for (abi in supportedAbis) {
                from(inputsDir) {
                    include("jni/$abi/libprotohub_zygisk.so")
                    eachFile { relativePath = RelativePath(true, "zygisk", "$abi.so") }
                }
            }
        }
    }
}
