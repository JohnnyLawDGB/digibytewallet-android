plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// AddressSanitizer for the C core. OPT-IN VIA A GRADLE PROPERTY ONLY:
//
//     ./gradlew :app:assembleMainnetDebug -PasanNative=true
//
// Deliberately NOT an edit to the default cFlags. On 2026-08-04 two experiment flags were left
// in that list with a "REVERT BEFORE COMMITTING" comment, got built into a device APK, and cost
// most of a day: one of them armed a back-pressure gate whose own header documents that it
// "pauses FOREVER" on a deep restore, and the resulting stall was mistaken for a wallet defect.
// A property defaults to off, cannot be forgotten in the working tree, and shows up in the
// command line that produced the build.
//
// ASan on Android also needs, on the app module: the runtime .so packaged next to ours, a
// wrap.sh that LD_PRELOADs it, and a debuggable build. See app/build.gradle.kts.
val asanNative = (project.findProperty("asanNative") as String?)?.toBoolean() ?: false

android {
    namespace = "app.aroundtheblock.wallet.native_core"
    compileSdk = 36
    ndkVersion = "27.0.12077973"

    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        externalNativeBuild {
            cmake {
                cFlags(
                    "-DANDROID_TOOLCHAIN=clang",
                    "-fstack-protector-strong",
                    "-fvisibility=hidden",
                    // Header proof-of-work / allowed-algorithm-by-height check level (see BRMerkleBlock.h):
                    // 2 = a header that fails either check is rejected; the peer is treated as misbehaving.
                    // (1 = compute, log "pow-mismatch" / "algo-by-height" and count, never reject.)
                    // The host KAT runner reads this line and builds every suite at the same level.
                    "-DDGB_HEADER_POW_CHECK=2",
                    // Header difficulty-target (MultiShield V4) check level (see BRMerkleBlock.h):
                    // 2 = a header whose target is not the one MultiShield V4 computes from its resident
                    //     ancestors is rejected and the peer treated as misbehaving.
                    // (1 = compute, log "diff-mismatch" / "diff-skip" and count, never reject: v4.0.86's
                    //  audit level. At 1, a peer could serve a header mined at the easiest target, have it
                    //  taken as the tip, and get a fabricated receive confirmed — internal D0-F2, reported
                    //  independently 2026-10-07. Raised to 2 after zero mismatches on real syncs.)
                    "-DDGB_HEADER_DIFF_CHECK=2"
                )
                if (asanNative) {
                    // -fno-omit-frame-pointer so the report carries a usable stack; -O1 keeps it
                    // readable without making the scan unusably slow on a Note 8.
                    //
                    // -fsanitize-recover=address is the one that matters for THIS run's purpose.
                    // Without it ASan aborts on the FIRST error, so a session reports exactly one
                    // defect and dies — which is the same one-at-a-time treadmill this build
                    // exists to escape. With it (plus halt_on_error=0 in wrap.sh) the app keeps
                    // running and every distinct site is reported in a single pass.
                    cFlags(
                        "-fsanitize=address",
                        "-fsanitize-recover=address",
                        "-fno-omit-frame-pointer",
                        "-O1",
                        "-g"
                    )
                }
                targets("core-lib")
                arguments("-DANDROID_TOOLCHAIN=clang")
            }
        }
        ndk {
            // One list for both modules: gradle.properties wallet.nativeAbis (:app packages the same).
            abiFilters += providers.gradleProperty("wallet.nativeAbis").get().split(",")
        }
    }

    externalNativeBuild {
        cmake {
            path("CMakeLists.txt")
        }
    }

    flavorDimensions += "network"
    productFlavors {
        create("mainnet") {
            dimension = "network"
            externalNativeBuild {
                cmake { cFlags("-DBITCOIN_TESTNET=0") }
            }
        }
        create("digiTestnet") {
            dimension = "network"
            externalNativeBuild {
                cmake { cFlags("-DBITCOIN_TESTNET=1") }
            }
        }
    }

    buildTypes {
        debug {
            // The adb hooks of docs/testing/cf-rebuild-device-run.md. BRPeerManager.h refuses them under NDEBUG.
            externalNativeBuild { cmake { cFlags("-DWALLET_DEBUG_HOOKS=1") } }
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
}

// KGP 2.3 made the `android { kotlinOptions { } }` properties a compile error; this is the
// compilerOptions form of the same setting (must match compileOptions.targetCompatibility).
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_1_8) }
}

dependencies {
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}
