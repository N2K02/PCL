import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0"
}

// Release builds get their version from CI (-PappVersion=1.x). Local builds default to 0.1,
// below every release, so the in-app updater and Android can install releases over them.
val appVersion = (findProperty("appVersion") as String?) ?: "0.1"
require(Regex("""\d+\.\d""").matches(appVersion)) {
    "appVersion must look like 5.7, got $appVersion"
}
val appVersionCode = appVersion.split(".").let { (major, minor) ->
    major.toInt() * 10 + minor.toInt()
}

android {
    ndkVersion = "28.2.13676358"
    sourceSets.getByName("main").jniLibs.srcDir(layout.buildDirectory.dir("generated/nativeAppJni").get().asFile)
    namespace = "com.pcl.app"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "com.pcl.app"
        minSdk = 26
        targetSdk = 37
        versionCode = (findProperty("appVersionCode") as String?)?.toIntOrNull() ?: appVersionCode
        versionName = appVersion + ((findProperty("appVersionSuffix") as String?) ?: "")
    }

    buildFeatures {
        compose = true
        aidl = true
    }


    signingConfigs {
        getByName("debug") {
            // Distribution restores the original keystore before Gradle configures the
            // project. PR checks without that private file use AGP's ordinary debug
            // signing identity instead of failing validation.
            val distributionKeystore = file("debug.keystore")
            if (distributionKeystore.isFile) {
                storeFile = distributionKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        getByName("debug") {
            versionNameSuffix = "-debug"
            signingConfig = signingConfigs.getByName("debug")
        }
        getByName("release") {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Preserve the existing signing identity for in-place upgrades.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Exact independently verified shared dashboard theme artifact.
val themeVersion = "0.1.0-exp-bbf520932885"
val themeAarSha256 = "dcb9757972cdc9c35683446157456371b9269a3ceb307e1c4f830e2b3878b812"
configurations.configureEach {
    resolutionStrategy.force("dev.n2k02:theme:$themeVersion")
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)
    implementation("dev.rikka.shizuku:api:13.1.5") { version { strictly("13.1.5") } }
    implementation("dev.rikka.shizuku:provider:13.1.5") { version { strictly("13.1.5") } }
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3:1.6.0-alpha03")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.compose.material:material-icons-extended")
}

 // Opt-in compile-only shared library evaluation; no production runtime cutover.
dependencies {
    implementation("dev.n2k02:theme:$themeVersion") { version { strictly(themeVersion) } }
        implementation("dev.n2k02:updater:0.1.0-exp-3de2e7f2c331") {
            version { strictly("0.1.0-exp-3de2e7f2c331") }
            // No automatic install while external telecom events are not reservable.
            exclude(group = "dev.rikka.shizuku", module = "provider")
        }
    testImplementation("junit:junit:4.13.2")
}

 
// Shared updater compatibility contract: every Android build must use a pinned
// dev.n2k02:updater version >= 0.1.19. This task is also available standalone.
val verifyComposeMaterial3RuntimeAbi = tasks.register("verifyComposeMaterial3RuntimeAbi") {
    group = "verification"
    description = "Fail the build if Material 3's compile and runtime versions diverge"
    doLast {
        val expected = "1.6.0-alpha03"
        val sharedPins = mapOf("theme" to themeVersion, "updater" to "0.1.0-exp-3de2e7f2c331")
        listOf("debugCompileClasspath", "debugRuntimeClasspath", "releaseCompileClasspath", "releaseRuntimeClasspath").forEach { configurationName ->
            val resolvedModules = configurations.getByName(configurationName)
                .incoming.resolutionResult.allComponents
                .mapNotNull { it.moduleVersion }
            val selectedVersions = resolvedModules
                .filter { it.group == "androidx.compose.material3" && it.name == "material3" }
                .map { it.version }
                .distinct()
            check(selectedVersions == listOf(expected)) {
                "$configurationName resolved Material 3 $selectedVersions instead of $expected; " +
                    "this can crash ModalBottomSheet with NoSuchMethodError."
            }
            sharedPins.forEach { (name, pin) ->
                val versions = resolvedModules.filter { it.group == "dev.n2k02" && it.name == name }
                    .map { it.version }.distinct()
                check(versions == listOf(pin)) {
                    "$configurationName resolved dev.n2k02:$name $versions instead of $pin"
                }
            }
        }
        println("Compose Material 3 compile/runtime ABI verified at $expected; shared pins $sharedPins")
    }
}

val verifySharedUpdaterVersion = tasks.register("verifySharedUpdaterVersion") {
    group = "verification"
    description = "Reject missing, dynamic, or outdated shared Android updater dependencies"
    doLast {
        val updaterDependencies = configurations
            .filter { it.name == "implementation" || it.name == "api" || it.name.endsWith("Implementation") }
            .flatMap { it.dependencies }
            .filter { it.group == "dev.n2k02" && it.name == "updater" }
        check(updaterDependencies.isNotEmpty()) {
            "Missing dev.n2k02:updater dependency. Require a pinned version >= 0.1.19."
        }
        updaterDependencies.forEach { dependency ->
            val version = dependency.version ?: error("dev.n2k02:updater must have a pinned version >= 0.1.19")
            // Only the independently verified exact experimental artifact is exempt from the stable minimum.
            if (version == "0.1.0-exp-3de2e7f2c331") return@forEach
            val segments = version.split('.').map { it.toIntOrNull() }
            check(segments.size >= 3 && segments.all { it != null }) {
                "dev.n2k02:updater:$version is not a pinned numeric release version."
            }
            val different = segments.filterNotNull().zip(listOf(0, 1, 19))
                .firstOrNull { (actual, minimum) -> actual != minimum }
            check(different == null || different.first > different.second) {
                "dev.n2k02:updater:$version is outdated; require >= 0.1.19."
            }
        }
    }
}
// preBuild precedes both release and debug APK builds; check covers verification.
tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach {
    dependsOn(verifySharedUpdaterVersion)
    dependsOn(verifyComposeMaterial3RuntimeAbi)
}

// Immutable artifacts verified by the shared updater/core publication and independent readback.
// Check original AAR bytes, not an AGP-transformed classes JAR, and enforce the resolved runtime graph.
val verifiedUpdaterVersion = "0.1.0-exp-3de2e7f2c331"
val verifiedUpdaterSha256 = "e43e422e92539bf870eb2dd0bd4e2c20a121e082e5e4bb79f49e06c5e6b4451f"
val verifiedNetworkCoreVersion = "0.1.0-exp-504f687a4a62"
val verifiedNetworkCoreSha256 = "298842d3409e41eabb88a9b21e39bf59fed641d81588f48f4f8a75f93d39d8ed"
// PCL owns its Bluetooth/voice engines; the updater is its only NetworkCore consumer.
// Substitute only the exact published full edge. Reject mixed engines rather than
// allowing packaging exclusions to conceal overlapping classes or native sonames.
configurations.configureEach {
    resolutionStrategy.dependencySubstitution {
        substitute(module("dev.n2k02:networkcore:$verifiedNetworkCoreVersion"))
            .using(module("dev.n2k02:networkcore-updater:$verifiedNetworkCoreVersion"))
    }
}
val verifySharedUpdateArtifacts = tasks.register("verifySharedUpdateArtifacts") {
    group = "verification"
    doLast {
        val pins = listOf(
            Triple("theme", themeVersion, themeAarSha256),
            Triple("updater", verifiedUpdaterVersion, verifiedUpdaterSha256),
            Triple("networkcore-updater", verifiedNetworkCoreVersion, verifiedNetworkCoreSha256),
        )
        for ((artifact, version, expectedSha) in pins) {
            val dep = dependencies.create("dev.n2k02:$artifact:$version@aar")
            val file = configurations.detachedConfiguration(dep).apply { isTransitive = false }.singleFile
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(65536)
                while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            check(actualSha == expectedSha) { "dev.n2k02:$artifact:$version AAR checksum mismatch" }
            logger.lifecycle("Verified original AAR dev.n2k02:$artifact:$version SHA-256 $actualSha")
        }
        // NetworkCore is an updater implementation dependency: runtime presence is mandatory,
        // it is not required to leak into the consumer compile API.
        for (name in listOf("debugCompileClasspath", "debugRuntimeClasspath", "releaseCompileClasspath", "releaseRuntimeClasspath")) {
            val graph = configurations.getByName(name).incoming.resolutionResult
            val selected = graph.allComponents.mapNotNull { it.moduleVersion }.filter { it.group == "dev.n2k02" }
            check(selected.none { it.name == "networkcore" }) { "$name contains the incompatible full NetworkCore" }
            for ((artifact, version, _) in pins) {
                val versions = selected.filter { it.name == artifact }.map { it.version }.distinct()
                check(versions == listOf(version) || (artifact == "networkcore-updater" && name.endsWith("CompileClasspath") && versions.isEmpty())) {
                    "$name resolved unverified dev.n2k02:$artifact $versions"
                }
            }
            if (name.endsWith("RuntimeClasspath")) {
                val edges = graph.allDependencies.filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>()
                    .filter { it.from.moduleVersion?.let { m -> m.group == "dev.n2k02" && m.name == "updater" } == true }
                    .filter { (it.requested as? org.gradle.api.artifacts.component.ModuleComponentSelector)?.let { req ->
                        req.group == "dev.n2k02" && req.module == "networkcore" && req.version == verifiedNetworkCoreVersion
                    } == true }
                check(edges.isNotEmpty() && edges.all { it.selected.moduleVersion?.let { m ->
                    m.group == "dev.n2k02" && m.name == "networkcore-updater" && m.version == verifiedNetworkCoreVersion
                } == true }) { "$name must substitute the exact published updater edge" }
            }
        }
    }
}
tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach {
    dependsOn(verifySharedUpdateArtifacts)
}

// Build our own bounded Rust module for each existing Android ABI. No prebuilt binaries are checked in.
val buildNativeApp by tasks.registering(Exec::class) {
    val source = rootProject.layout.projectDirectory.dir("native")
    val destination = layout.buildDirectory.dir("generated/nativeAppJni")
    workingDir(source.asFile)
    inputs.files(fileTree(source.asFile) { include("src/**", "secure-transport/src/**", "secure-transport/Cargo.toml", "secure-transport/Cargo.lock", "voice-engine/src/**", "voice-engine/Cargo.toml", "voice-engine/Cargo.lock", "Cargo.toml", "Cargo.lock", "rust-toolchain.toml", "build-android.sh", "jni.c") })
    outputs.dir(destination)
    commandLine("bash", source.file("build-android.sh").asFile.absolutePath, destination.get().asFile.absolutePath)
}
tasks.matching { it.name == "preBuild" || it.name.matches(Regex("merge.*JniLibFolders")) }.configureEach {
    dependsOn(buildNativeApp)
}

// Hosted Linux unit tests must execute the real native module rather than only its fallback.
if (System.getProperty("os.name").startsWith("Linux")) {
    val hostNativeOutput = layout.buildDirectory.dir("generated/nativeHostTest")
    val buildHostNativeApp by tasks.registering(Exec::class) {
        dependsOn(buildNativeApp)
        val source = rootProject.layout.projectDirectory.dir("native")
        inputs.files(fileTree(source.asFile) { include("src/**", "secure-transport/src/**", "secure-transport/Cargo.toml", "secure-transport/Cargo.lock", "voice-engine/src/**", "voice-engine/Cargo.toml", "voice-engine/Cargo.lock", "Cargo.toml", "Cargo.lock", "rust-toolchain.toml", "test-host.sh", "jni.c") })
        outputs.dir(hostNativeOutput)
        commandLine("bash", source.file("test-host.sh").asFile.absolutePath, hostNativeOutput.get().asFile.absolutePath)
    }
    tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
        dependsOn(buildHostNativeApp)
        systemProperty("java.library.path", hostNativeOutput.get().asFile.absolutePath)
        systemProperty("n2k02.native.required", "true")
    }
}
