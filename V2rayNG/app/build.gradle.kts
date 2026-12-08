import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    id("com.jaredsburrows.license")
}

android {
    namespace = "com.v2ray.ang"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.hotarunet.client"
        minSdk = 24
        targetSdk = 35
        versionCode = 791
        versionName = "2.3.48"

        val abiFilterList = (properties["ABI_FILTERS"] as? String)?.split(';')
        splits {
            abi {
                isEnable = true
                reset()
                if (!abiFilterList.isNullOrEmpty()) {
                    include(*abiFilterList.toTypedArray())
                } else {
                    include(
                        "arm64-v8a",
                        "armeabi-v7a",
                        "x86_64",
                        "x86"
                    )
                }
                isUniversalApk = abiFilterList.isNullOrEmpty()
            }
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            // HotaruNet delivery standard: V1 + V2 + V3 signing. minSdk 24 lets AGP
            // skip V1 (JAR) signing, so it is forced on explicitly.
            isV1SigningEnabled = true
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true

            // CI overrides these through -Pandroid.injected.signing.*.
            val injectedPath = (project.findProperty("android.injected.signing.store.file") as? String)
            val injectedPassword = (project.findProperty("android.injected.signing.store.password") as? String)
            val injectedAlias = (project.findProperty("android.injected.signing.key.alias") as? String)
            val injectedKeyPassword = (project.findProperty("android.injected.signing.key.password") as? String)

            if (injectedPath != null) {
                storeFile = file(injectedPath)
                storePassword = injectedPassword
                keyAlias = injectedAlias
                keyPassword = injectedKeyPassword
            } else {
                val localStore = System.getenv("HOTARU_KEYSTORE_PATH")
                if (!localStore.isNullOrBlank()) {
                    storeFile = file(localStore)
                    storePassword = System.getenv("HOTARU_KEYSTORE_PASSWORD")
                    keyAlias = System.getenv("HOTARU_KEY_ALIAS")
                    keyPassword = System.getenv("HOTARU_KEY_PASSWORD")
                }
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }

    flavorDimensions.add("distribution")
    productFlavors {
        create("fdroid") {
            dimension = "distribution"
            applicationIdSuffix = ".fdroid"
            buildConfigField("String", "DISTRIBUTION", "\"F-Droid\"")
        }
        create("playstore") {
            dimension = "distribution"
            buildConfigField("String", "DISTRIBUTION", "\"Play Store\"")
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.directories.add("libs")
            jniLibs.directories.add(layout.buildDirectory.dir("hotaru_native/jniLibs").get().asFile.absolutePath)
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    applicationVariants.all {
        val variant = this
        val isFdroid = variant.productFlavors.any { it.name == "fdroid" }
        if (isFdroid) {
            val versionCodes =
                mapOf(
                    "armeabi-v7a" to 2, "arm64-v8a" to 1, "x86" to 4, "x86_64" to 3, "universal" to 0
                )

            variant.outputs
                .map { it as com.android.build.gradle.internal.api.ApkVariantOutputImpl }
                .forEach { output ->
                    val abi = output.getFilter("ABI") ?: "universal"
                    output.outputFileName = "HotaruNet_${variant.versionName}-fdroid_${abi}.apk"
                    if (versionCodes.containsKey(abi)) {
                        output.versionCodeOverride =
                            (100 * variant.versionCode + versionCodes[abi]!!).plus(5000000)
                    } else {
                        return@forEach
                    }
                }
        } else {
            val versionCodes =
                mapOf("armeabi-v7a" to 4, "arm64-v8a" to 4, "x86" to 4, "x86_64" to 4, "universal" to 4)

            variant.outputs
                .map { it as com.android.build.gradle.internal.api.ApkVariantOutputImpl }
                .forEach { output ->
                    val abi = if (output.getFilter("ABI") != null)
                        output.getFilter("ABI")
                    else
                        "universal"

                    output.outputFileName = "HotaruNet_${variant.versionName}_${abi}.apk"
                    if (versionCodes.containsKey(abi)) {
                        output.versionCodeOverride =
                            (1000000 * versionCodes[abi]!!).plus(variant.versionCode)
                    } else {
                        return@forEach
                    }
                }
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    androidResources {
        generateLocaleConfig = true
        localeFilters += listOf(
            "en",
            "zh-rCN",
            "zh-rTW",
            "vi",
            "ru",
            "fa",
            "ar",
            "az",
            "bn",
            "bqi-rIR"
        )
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.useJUnitPlatform()
            // Treat Jupiter discovery warnings as failures: JUnit 4 failed on an invalid @Test
            // method, such as one that returns a value, while Jupiter only warns and skips it.
            // The key is @API(status = EXPERIMENTAL) in JUnit 6; after a JUnit upgrade, check
            // that a temporary `@Test fun probe() = 1` still fails the unit test task.
            it.systemProperty("junit.platform.discovery.issue.severity.critical", "WARNING")
        }
    }

}

dependencies {
    // Core Libraries
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar", "*.jar"))))

    // AndroidX Core Libraries
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)

    // Compose Libraries
    implementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(platform(libs.androidx.compose.bom))

    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.coil.compose)

    debugImplementation(libs.androidx.compose.ui.tooling)

    // Data and Storage Libraries
    implementation(libs.mmkv.static)
    implementation(libs.gson)
    implementation(libs.okhttp)

    // Reactive and Utility Libraries
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.core)

    // QR Code: CameraX + ZXing
    implementation(libs.camerax.core)
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.compose)
    implementation(libs.core) // zxing core

    // AndroidX Lifecycle and Architecture Components
    implementation(libs.lifecycle.viewmodel.ktx)
    implementation(libs.lifecycle.runtime.ktx)

    // Background Task Libraries
    implementation(libs.work.runtime.ktx)
    implementation(libs.work.multiprocess)

    // Reorderable list
    implementation(libs.reorderable)

    // Testing Libraries
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    testImplementation(libs.mockito.core)
    testImplementation(libs.mockito.kotlin)
    coreLibraryDesugaring(libs.desugar.jdk.libs)
}

fun findNdkPrebuiltBinDir(sdkDir: File): File {
    val osName = System.getProperty("os.name").lowercase()
    val hostTag = when {
        osName.contains("win") -> "windows-x86_64"
        osName.contains("mac") -> "darwin-x86_64"
        else -> "linux-x86_64"
    }
    val ndkRoot = System.getenv("ANDROID_NDK_HOME")?.let(::File)?.takeIf { it.exists() }
        ?: File(sdkDir, "ndk").listFiles()?.filter { it.isDirectory }?.maxByOrNull { it.name }
        ?: error("Android NDK is required to compile libhotaruguard.so")
    val prebuiltDir = File(ndkRoot, "toolchains/llvm/prebuilt/$hostTag/bin")
    if (!prebuiltDir.exists()) {
        // Apple Silicon NDK falls back to darwin-x86_64; try first available toolchain dir if needed
        val fallback = File(ndkRoot, "toolchains/llvm/prebuilt").listFiles()?.firstOrNull()?.let { File(it, "bin") }
        if (fallback != null && fallback.exists()) return fallback
        error("NDK LLVM toolchain bin directory not found under $ndkRoot")
    }
    return prebuiltDir
}

val buildHotaruGuardNative = tasks.register("buildHotaruGuardNative") {
    val cppSrc = file("src/main/cpp/hotaru_guard.cpp")
    val nativeOutRoot = layout.buildDirectory.dir("hotaru_native")

    fun resolveBuildSecret(envKey: String, secretFileName: String): String {
        val fromProp = (project.findProperty(envKey) as? String)?.trim()?.takeIf { it.isNotEmpty() }
        if (fromProp != null) return fromProp
        val fromEnv = System.getenv(envKey)?.trim()?.takeIf { it.isNotEmpty() }
        if (fromEnv != null) return fromEnv
        val secretFile = rootProject.file("../../.secrets/$secretFileName")
        if (secretFile.isFile) {
            val fromFile = secretFile.readText(Charsets.UTF_8).trim()
            if (fromFile.isNotEmpty()) return fromFile
        }
        error("$envKey is required (Gradle property, environment variable, or .secrets/$secretFileName)")
    }

    fun sha256Hex(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { b -> "%02x".format(b) }

    val aesKeyB64 = resolveBuildSecret("HOTARU_AES_KEY", "aes_key.txt")
    val aesKeyBytes = Base64.getDecoder().decode(aesKeyB64)
    require(aesKeyBytes.size == 32) { "HOTARU_AES_KEY must decode to 32 bytes" }
    val subUrl = resolveBuildSecret("HOTARU_SUB_URL", "sub_url.txt")
    val mirrorRaw = resolveBuildSecret("HOTARU_MIRROR_RAW", "mirror_raw.txt")
    val mirrorCdn = resolveBuildSecret("HOTARU_MIRROR_CDN", "mirror_cdn.txt")
    val mirrorCdnMain = resolveBuildSecret("HOTARU_MIRROR_CDN_MAIN", "mirror_cdn_main.txt")
    val telemetryUrl = resolveBuildSecret("HOTARU_TELEMETRY_URL", "telemetry_url.txt")
    val telemetrySecret = resolveBuildSecret("HOTARU_TELEMETRY_SECRET", "telemetry_secret.txt")

    inputs.file(cppSrc)
    inputs.property("aesKeySha", sha256Hex(aesKeyB64))
    inputs.property("subUrlSha", sha256Hex(subUrl))
    inputs.property("mirrorRawSha", sha256Hex(mirrorRaw))
    inputs.property("mirrorCdnSha", sha256Hex(mirrorCdn))
    inputs.property("mirrorCdnMainSha", sha256Hex(mirrorCdnMain))
    inputs.property("telemetryUrlSha", sha256Hex(telemetryUrl))
    inputs.property("telemetrySecretSha", sha256Hex(telemetrySecret))
    inputs.property("vaultUrlsVersion", "OneForAllHub/HotaruNet/v5-env-vault")
    outputs.dir(nativeOutRoot.map { it.dir("jniLibs") })

    doLast {
        val outBase = nativeOutRoot.get().asFile
        val incDir = File(outBase, "include").apply { mkdirs() }
        val jniRoot = File(outBase, "jniLibs").apply { mkdirs() }

        val entries = listOf(
            aesKeyBytes,                                                                                // 0: AES_KEY
            subUrl.toByteArray(Charsets.UTF_8),                                                         // 1: SUB_URL
            "public-cdn".toByteArray(Charsets.UTF_8),                                                   // 2: unused legacy slot
            mirrorRaw.toByteArray(Charsets.UTF_8),                                                      // 3: MIRROR_RAW
            mirrorCdn.toByteArray(Charsets.UTF_8),                                                      // 4: MIRROR_CDN
            mirrorCdnMain.toByteArray(Charsets.UTF_8),                                                  // 5: MIRROR_CDN_MAIN
            "https://github.com/OneForAllHub/HotaruNet".toByteArray(Charsets.UTF_8),                    // 6: APP_REPO
            "https://api.github.com/repos/OneForAllHub/HotaruNet/releases".toByteArray(Charsets.UTF_8), // 7: APP_API
            "https://github.com/OneForAllHub/HotaruNet/issues".toByteArray(Charsets.UTF_8),             // 8: APP_ISSUES
            "https://raw.githubusercontent.com/OneForAllHub/HotaruNet/main/PRIVACY.md".toByteArray(Charsets.UTF_8), // 9: APP_PRIVACY
            telemetryUrl.toByteArray(Charsets.UTF_8),                                                   // 10: TELEMETRY_URL
            telemetrySecret.toByteArray(Charsets.UTF_8),                                                // 11: TELEMETRY_SECRET
        )

        val rng = SecureRandom()
        val hdr = StringBuilder()
        hdr.append("#pragma once\n#include <stdint.h>\n\n")
        hdr.append("struct HotaruVaultEntry {\n")
        hdr.append("    uint16_t len;\n    uint8_t rot;\n    uint8_t mult;\n    uint64_t seed;\n    const uint8_t* data;\n};\n\n")

        val metaList = mutableListOf<String>()
        entries.forEachIndexed { id, plain ->
            val seed = rng.nextLong().toULong()
            val rot = rng.nextInt(256) and 0xFF
            val mult = ((rng.nextInt(127) * 2) + 1) and 0xFF
            val enc = IntArray(plain.size) { i ->
                val r = (rot + i) % 7 + 1
                val p = plain[i].toInt() and 0xFF
                val rotByte = ((p shl r) or (p ushr (8 - r))) and 0xFF
                val s = seed + i.toULong() * 0x9E3779B97F4A7C15UL
                val k = (((s xor (s shr 27)) * mult.toULong()) + (i.toULong() * 17UL)).toInt() and 0xFF
                rotByte xor k
            }
            hdr.append("static const uint8_t kVaultData$id[${plain.size}] = {")
            hdr.append(enc.joinToString(",") { "0x%02x".format(it) })
            hdr.append("};\n")
            metaList.add("{${plain.size}, ${rot}U, ${mult}U, ${seed}ULL, kVaultData$id}")
        }
        hdr.append("\nstatic const int HOTARU_VAULT_COUNT = ${entries.size};\n")
        hdr.append("static const HotaruVaultEntry kHotaruVault[${entries.size}] = {\n    ")
        hdr.append(metaList.joinToString(",\n    "))
        hdr.append("\n};\n")
        File(incDir, "hotaru_vault_gen.h").writeText(hdr.toString(), Charsets.UTF_8)

        val ndkBin = findNdkPrebuiltBinDir(android.sdkDirectory)
        val isWin = System.getProperty("os.name").lowercase().contains("win")
        val cmdExt = if (isWin) ".cmd" else ""
        val exeExt = if (isWin) ".exe" else ""
        val stripBin = File(ndkBin, "llvm-strip$exeExt").absolutePath

        val abiMap = linkedMapOf(
            "arm64-v8a" to "aarch64-linux-android24-clang++$cmdExt",
            "armeabi-v7a" to "armv7a-linux-androideabi24-clang++$cmdExt",
            "x86_64" to "x86_64-linux-android24-clang++$cmdExt",
            "x86" to "i686-linux-android24-clang++$cmdExt",
        )
        val filterAbis = (project.findProperty("ABI_FILTERS") as? String)?.split(';')?.filter { it.isNotBlank() }?.toSet()
        for ((abi, compilerName) in abiMap) {
            if (filterAbis != null && abi !in filterAbis) continue
            val compiler = File(ndkBin, compilerName)
            require(compiler.exists()) { "Missing NDK compiler: ${compiler.absolutePath}" }
            val abiDir = File(jniRoot, abi).apply { mkdirs() }
            val outSo = File(abiDir, "libhotaruguard.so")
            val compileRes = ProcessBuilder(
                compiler.absolutePath,
                "-shared", "-fPIC", "-std=c++17", "-O3",
                "-nostdlib++", "-fvisibility=hidden", "-fno-rtti", "-fno-exceptions",
                "-ffunction-sections", "-fdata-sections", "-fstack-protector-strong",
                "-Wl,--gc-sections", "-Wl,-z,relro,-z,now",
                "-I${incDir.absolutePath}",
                cppSrc.absolutePath,
                "-o", outSo.absolutePath,
            ).redirectErrorStream(true).start()
            val compileLog = compileRes.inputStream.bufferedReader().readText()
            check(compileRes.waitFor() == 0) { "hotaru_guard compile failed for $abi:\n$compileLog" }

            val stripRes = ProcessBuilder(stripBin, "--strip-all", outSo.absolutePath)
                .redirectErrorStream(true).start()
            val stripLog = stripRes.inputStream.bufferedReader().readText()
            check(stripRes.waitFor() == 0) { "llvm-strip failed for $abi:\n$stripLog" }
        }
    }
}

tasks.named("preBuild").configure {
    dependsOn(buildHotaruGuardNative)
}

