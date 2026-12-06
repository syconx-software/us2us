import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.security.MessageDigest

// The live core: vault and Keystore, SQLCipher storage, network supervision, media preparation
// and the messaging engine on :core.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.syconx.us2us.runtime"
    // Platform 37.0 is installed as android-37.0, which AGP 9.0 only finds through the minor level.
    compileSdk {
        version = release(37) { minorApiLevel = 0 }
    }
    defaultConfig {
        minSdk = 28
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
        // libsignal-android declares that it needs core library desugaring.
        isCoreLibraryDesugaringEnabled = true
    }
    // The instrumented tests' APK: Android libsignal only, never the desktop binaries of
    // libsignal-client (see app/build.gradle.kts).
    packaging {
        jniLibs { excludes += setOf("**/*.dylib", "**/*.dll") }
        resources { excludes += setOf("**/*.dylib", "**/*.dll", "libsignal_jni*.so") }
    }
    // pqkit for sealed envelope v2 (PROTOCOL.md §6.5): prebuilt libraries and their generated Kotlin,
    // checked against vendor/pqkit/SOURCE.json before every build (verifyPqKit below).
    sourceSets.getByName("main") {
        jniLibs.directories.add(rootProject.file("vendor/pqkit/jniLibs").path)
        kotlin.directories.add(rootProject.file("vendor/pqkit/kotlin").path)
    }
    testOptions {
        // Robolectric 4.17 runs up to API 36.
        targetSdk = 36
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.systemProperty("robolectric.graphicsMode", "NATIVE")
                it.maxHeapSize = "2g"
                // Robolectric reaches into FileDescriptor internals, which JDK 23 does not export.
                it.jvmArgs("--add-opens=java.base/jdk.internal.access=ALL-UNNAMED", "--add-exports=java.base/jdk.internal.access=ALL-UNNAMED")
                // The live community test (scripts/interop.sh) runs only when these are set; never reuse
                // a result produced against another relay or another iOS run.
                it.inputs.property("relayUrl", providers.environmentVariable("RELAY_URL").orElse(""))
                it.inputs.property("communityDir", providers.environmentVariable("COMMUNITY_DIR").orElse(""))
                // pqkit built for this machine (vendor/pqkit/SOURCE.json, "host"): the tests that need the real
                // library run only when it is given, and say they were skipped otherwise.
                val pqkitHost = providers.environmentVariable("PQKIT_HOST_LIBRARY_DIR").orElse("")
                it.inputs.property("pqkitHostLibraryDir", pqkitHost)
                pqkitHost.get().takeIf(String::isNotEmpty)?.let { dir -> it.systemProperty("jna.library.path", dir) }
                // The cross-implementation vectors of sealed envelope v2 (spec/test-vectors, sealed-v2.json).
                it.systemProperty("us2us.specDir", rootProject.file("../spec").absolutePath)
                it.inputs.files(rootProject.fileTree("../spec/test-vectors") { include("*/sealed-v2.json") })
                    .withPropertyName("sealedV2Vectors").withPathSensitivity(PathSensitivity.RELATIVE)
            }
        }
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_21) }
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    api(project(":core"))
    // SQLCipher's AAR alone: its database classes run on androidx.sqlite, declared next to it.
    implementation(variantOf(libs.sqlcipher.android) { artifactType("aar") })
    implementation(libs.androidx.sqlite)
    implementation(libs.androidx.biometric)
    implementation(libs.fragment.ktx)
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.process)
    implementation(libs.media3.transformer)
    implementation(libs.androidx.exifinterface)
    implementation(libs.kotlinx.coroutines.android)
    // JNA runs pqkit's generated Kotlin (vendor/pqkit); the @aar brings libjnidispatch.so for Android.
    implementation(variantOf(libs.jna) { artifactType("aar") })

    testImplementation(testFixtures(project(":core")))
    testImplementation(libs.robolectric)
    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
    // The desktop JNA (its dispatch library for this machine) for the JVM tests that load pqkit.
    testImplementation(libs.jna)
    // Reads and writes spec/test-vectors/*/sealed-v2.json.
    testImplementation(libs.kotlinx.serialization.json)

    androidTestImplementation(libs.libsignal.android)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.kotlinx.coroutines.test)
}

// The vendored pqkit (vendor/pqkit): every library and the generated Kotlin exactly as SOURCE.json records them.
val verifyPqKit by tasks.registering {
    val vendor = rootProject.file("vendor/pqkit")
    inputs.dir(vendor)
    doLast {
        @Suppress("UNCHECKED_CAST")
        val files = (groovy.json.JsonSlurper().parse(File(vendor, "SOURCE.json")) as Map<String, Any>)["files"] as Map<String, Map<String, Any>>
        val present = vendor.walkTopDown().filter { it.isFile && it.name != "SOURCE.json" }.map { it.relativeTo(vendor).invariantSeparatorsPath }.toSet()
        check(present == files.keys) { "pqkit files differ from vendor/pqkit/SOURCE.json" }
        files.forEach { (path, entry) ->
            val hash = MessageDigest.getInstance("SHA-256").digest(File(vendor, path).readBytes()).joinToString("") { "%02x".format(it) }
            check(hash == entry["sha256"]) { "pqkit checksum mismatch: $path" }
        }
    }
}
tasks.named("preBuild") { dependsOn(verifyPqKit) }
