import java.io.File
import java.util.Properties
import javax.tools.ToolProvider

plugins {
    id("com.android.application")
}

val customTabsShimSrcDir = layout.projectDirectory.dir("shim-src")
val customTabsShimClassesDir = layout.buildDirectory.dir("intermediates/customtabs-shim-classes").get().asFile
val customTabsShimAssetsDir = layout.buildDirectory.dir("generated/customtabsShimAssets").get().asFile

fun resolveAndroidSdkRoot(projectDir: File): File {
    val envHome = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
    if (!envHome.isNullOrBlank()) {
        val f = File(envHome)
        if (f.isDirectory) return f
    }
    val localPropsFile = File(projectDir.parentFile, "local.properties")
    if (localPropsFile.isFile) {
        val props = Properties()
        localPropsFile.inputStream().use { props.load(it) }
        val sdkDir = props.getProperty("sdk.dir")
        if (!sdkDir.isNullOrBlank()) {
            val f = File(sdkDir)
            if (f.isDirectory) return f
        }
    }
    error("Unable to locate Android SDK for compileCustomTabsShimDex")
}

fun findAndroidJar(sdkRoot: File): File {
    val preferred = File(sdkRoot, "platforms/android-37.0/android.jar")
    if (preferred.isFile) return preferred
    return File(sdkRoot, "platforms")
        .listFiles()
        ?.mapNotNull { dir -> File(dir, "android.jar").takeIf { it.isFile } }
        ?.maxByOrNull { it.parentFile.name }
        ?: error("Unable to find android.jar under ${sdkRoot.absolutePath}/platforms")
}

fun findD8Executable(sdkRoot: File): File {
    val isWindows = System.getProperty("os.name").lowercase().contains("win")
    val exeName = if (isWindows) "d8.bat" else "d8"
    val preferred = File(sdkRoot, "build-tools/37.0.0/$exeName")
    if (preferred.isFile) return preferred
    return File(sdkRoot, "build-tools")
        .listFiles()
        ?.mapNotNull { dir -> File(dir, exeName).takeIf { it.isFile } }
        ?.maxByOrNull { it.parentFile.name }
        ?: error("Unable to find $exeName under ${sdkRoot.absolutePath}/build-tools")
}

val compileCustomTabsShimDex = tasks.register("compileCustomTabsShimDex") {
    inputs.dir(customTabsShimSrcDir)
    outputs.dir(customTabsShimAssetsDir)
    doLast {
        val sdkRoot = resolveAndroidSdkRoot(project.projectDir)
        val androidJar = findAndroidJar(sdkRoot)
        val d8Exe = findD8Executable(sdkRoot)

        val classesDir = customTabsShimClassesDir
        val outAssetsDir = customTabsShimAssetsDir
        val dexTempDir = File(classesDir.parentFile, "customtabs-shim-dex")

        classesDir.deleteRecursively()
        dexTempDir.deleteRecursively()
        outAssetsDir.mkdirs()
        classesDir.mkdirs()
        dexTempDir.mkdirs()

        val javaFiles = customTabsShimSrcDir.asFileTree.matching { include("**/*.java") }.files.sortedBy { it.path }
        if (javaFiles.isEmpty()) error("No shim-src Java files found")

        val compiler = ToolProvider.getSystemJavaCompiler()
            ?: error("JDK ToolProvider system Java compiler unavailable")
        val args = mutableListOf(
            "-Xlint:-options",
            "-source", "8",
            "-target", "8",
            "-bootclasspath", androidJar.absolutePath,
            "-d", classesDir.absolutePath
        )
        args.addAll(javaFiles.map { it.absolutePath })
        val javacRc = compiler.run(null, null, null, *args.toTypedArray())
        if (javacRc != 0) error("javac failed for CustomTabs shim sources with exit code $javacRc")

        val classFiles = classesDir.walkTopDown().filter { it.isFile && it.extension == "class" }.map { it.absolutePath }.sorted().toList()
        if (classFiles.isEmpty()) error("No compiled .class files produced for CustomTabs shim")

        val d8Cmd = mutableListOf(
            d8Exe.absolutePath,
            "--min-api", "28",
            "--lib", androidJar.absolutePath,
            "--output", dexTempDir.absolutePath
        )
        d8Cmd.addAll(classFiles)
        val proc = ProcessBuilder(d8Cmd).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText()
        val d8Rc = proc.waitFor()
        if (d8Rc != 0) error("d8 failed with exit code $d8Rc:\n$output")

        val builtDex = File(dexTempDir, "classes.dex")
        if (!builtDex.isFile || builtDex.length() == 0L) error("d8 did not produce classes.dex")
        builtDex.copyTo(File(outAssetsDir, "customtabs_shim.dex"), overwrite = true)
    }
}

android {
    namespace = "com.scluzlep.fxplusmodule"
    compileSdk = 37

    sourceSets.named("main") {
        assets.directories.add(customTabsShimAssetsDir.absolutePath)
    }

    defaultConfig {
        applicationId = "com.scluzlep.fxplusmodule"
        minSdk = 28
        targetSdk = 36
        versionCode = System.getenv("FXPLUS_VERSION_CODE")?.toIntOrNull() ?: 1005001
        versionName = System.getenv("FXPLUS_VERSION_NAME")?.takeIf { it.isNotBlank() } ?: "1.5"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        aidl = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("org.luckypray:dexkit:2.3.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

tasks.named("preBuild") {
    dependsOn(compileCustomTabsShimDex)
}
tasks.matching {
    (it.name.startsWith("merge") || it.name.startsWith("generate") || it.name.startsWith("lint")) &&
        it.name.contains("Assets")
}.configureEach {
    dependsOn(compileCustomTabsShimDex)
}
tasks.matching { it.name.startsWith("test") && it.name.endsWith("UnitTest") }.configureEach {
    dependsOn(compileCustomTabsShimDex)
}
