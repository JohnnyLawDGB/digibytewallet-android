plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
    id("io.gitlab.arturbosch.detekt")
}

detekt {
    config.setFrom("$rootDir/config/detekt.yml")
    buildUponDefaultConfig = true
}

android {
    namespace = "app.aroundtheblock.wallet.core"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Must match native module's flavor dimension
    flavorDimensions += "network"
    productFlavors {
        create("mainnet") { dimension = "network" }
        create("digiTestnet") { dimension = "network" }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets {
        // Expose Room schema JSON files to MigrationTestHelper via test assets
        getByName("androidTest").assets.srcDir("$projectDir/schemas")
    }

    // The unit tests read answers of exactly the largest size the wallet accepts
    // (BoundedEndpointsTest: a 32 MiB reconcile batch). Holding one as bytes, as text and as a
    // parsed tree takes a few hundred megabytes for a moment. On Gradle's default 512 MB worker
    // heap that fit or did not fit depending on what earlier tests had left behind, so the case
    // failed about one full run in three with no code cause (TEST-FLAKE-RECONCILE-CAP). Measured
    // 2026-11-25: an allocation on this path threw OutOfMemoryError, in the JSON parse with 140 MB
    // free of 512 in one run, and in the test's own fixture at lower heaps in the reviewer's. The
    // heap is set, not left to the default.
    testOptions {
        unitTests.all {
            it.maxHeapSize = "1536m"
            // MediaParserBoxesTest reads a table in it. Undeclared, a change to the table alone left the tests up to date.
            it.inputs.file(rootProject.file("docs/superpowers/specs/2026-11-22-asset-media-player-design.md"))
                .withPropertyName("mediaPlayerDesign").withPathSensitivity(PathSensitivity.RELATIVE)
            // MediaParserOracleTest's other runs. Undeclared, one of 30,000 inputs was answered from the cache of one of 1,000.
            for (name in listOf("MEDIA_FUZZ_INPUTS", "MEDIA_FUZZ_SEED")) it.inputs.property(name, providers.environmentVariable(name).orElse(""))
        }
    }
}

// KGP 2.3 made the `android { kotlinOptions { } }` properties a compile error; this is the
// compilerOptions form of the same setting (must match compileOptions.targetCompatibility).
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(project(":native"))

    // Room + SQLCipher
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    // Artifact-only `@aar` notation (also implies non-transitive) can't be
    // expressed as a catalog module coordinate — only the version comes from
    // the catalog. See the note in gradle/libs.versions.toml.
    implementation("net.zetetic:sqlcipher-android:${libs.versions.sqlcipher.get()}@aar")
    implementation(libs.androidx.sqlite.ktx)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // OkHttp (for price API)
    implementation(libs.okhttp)

    // Argon2 for PIN hashing
    implementation(libs.argon2)

    // Tor via kmp-tor (NO-EXEC mode — Tor loaded in-process via dlopen, not
    // exec'd as a child process). Required because we package native libs
    // uncompressed (jniLibs.useLegacyPackaging = false) for 16 KB page-size
    // compatibility: exec mode needs libtor.so EXTRACTED to nativeLibraryDir,
    // which uncompressed packaging doesn't do, so exec mode fails to find it.
    // No-exec also avoids the SELinux exec-from-data-dir denials newer Android
    // (15/16) enforces — more robust on modern devices.
    implementation(libs.kmp.tor.runtime)
    implementation(libs.kmp.tor.resource.noexec)

    // security-crypto: HubTokenStore (dgb_hub_session) + the one-time legacy PIN-store reader
    // (PIN-STORE); remove when both are gone.
    implementation(libs.androidx.security.crypto)

    // BiometricPrompt
    implementation(libs.androidx.biometric)

    // Testing
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockk)
    // org.json real implementation for unit tests (Android stubs are empty)
    testImplementation(libs.org.json)
    // A local HTTP/1.1 and HTTP/2 server for tests, at the version of the OkHttp that ships.
    testImplementation(libs.okhttp.mockwebserver)
    // The player's own container parsers, run on the JVM over what the file check lets through.
    testImplementation(libs.androidx.media3.extractor)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.room.testing)
    androidTestImplementation(libs.kotlinx.coroutines.test)
}
