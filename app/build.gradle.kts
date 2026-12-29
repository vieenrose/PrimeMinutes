plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// The LiteRT runtime of every graph (speech, speakers, summarizer). Its version is part of the names of the weight caches
// it writes on the phone (BuildConfig + CMake), so changing this line alone retires the old ones, forward or back.
val litertVersion = "2.5.0"

android {
    namespace = "studio.primeminutes"
    // Compose 1.13.1 (BOM 2026.12.00) AARs require compileSdk 37.1 (minCompileMinorSdk=1);
    // targetSdk/minSdk are unchanged.
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    // -PpmEval (tools/quality-eval/run_harness.sh): the host quality harness needs the app's assets
    // (OpenCC tables) under Robolectric. Off by default: the other unit tests do not need them.
    if (project.hasProperty("pmEval")) testOptions.unitTests.isIncludeAndroidResources = true

    // Pin the NDK so F-Droid's build server uses the same toolchain we test with.
    ndkVersion = "29.0.14206865"

    defaultConfig {
        manifestPlaceholders["appLabel"] = "@string/app_name"
        applicationId = "studio.primeminutes"
        minSdk = 26          // MediaCodec PCM-float output + reasonable native perf
        targetSdk = 35
        versionCode = 229
        versionName = "0.62.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "LITERT_VERSION", "\"$litertVersion\"")

        ndk {
            // arm64 is the only ABI worth shipping for on-device LLM perf. Override with
            // -PprimeminutesAbi=x86_64 to build for an emulator (provide a matching ORT via
            abiFilters += ((project.findProperty("primeminutesAbi") as String?) ?: "arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                // Build the LiteRT MOSS engine (primeminutes-mosslite) from source.
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DCMAKE_BUILD_TYPE=Release",
                    // libLiteRt.so for the mobile reader (mfa/), extracted from the LiteRT AAR.
                    "-DLITERT_SO_DIR=${layout.buildDirectory.dir("litert/jni").get().asFile.absolutePath}",
                    "-DLITERT_VERSION=$litertVersion",
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // Release signing is driven by env vars so CI can inject a keystore from secrets and
    // local/debug builds still work without any.
    val keystorePath = System.getenv("PRIMEMINUTES_KEYSTORE")
    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("PRIMEMINUTES_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("PRIMEMINUTES_KEY_ALIAS")
                keyPassword = System.getenv("PRIMEMINUTES_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            // -PisolatedTestId installs the instrumented build under its own application id so it
            // coexists with an installed release build. Without it, a debug-signed install of the
            // same id forces an uninstall, taking the user's session library and models with it.
            if (project.hasProperty("isolatedTestId")) applicationIdSuffix = ".androidtest"
            // ...and under a name of its own, so the share sheet and launcher tell the two apart.
            manifestPlaceholders["appLabel"] =
                if (project.hasProperty("isolatedTestId")) "Prime Minutes test" else "@string/app_name"
            // -PminifyDebug runs the debug build through R8 with the RELEASE keep rules, so
            // JNI-by-name breakage — which cannot reproduce in a normal debug build — is testable
            // on device. This is how the LiteRT-LM SamplerConfig abort was caught; without it the
            // whole instrumented suite passes while every release-build summarize kills the app.
            if (project.hasProperty("minifyDebug")) {
                isMinifyEnabled = true
                proguardFiles(
                    getDefaultProguardFile("proguard-android-optimize.txt"),
                    "proguard-rules.pro",
                    "proguard-debug-tests.pro",
                )
                // ...and the instrumentation APK, which AGP then minifies too when both are built together.
                testProguardFiles("proguard-android-test.pro")
            }
        }
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (keystorePath != null) signingConfig = signingConfigs.getByName("release")
            // -PreleaseSmoke builds this exact release (only the release keep rules, NOT
            // proguard-debug-tests.pro, which keeps studio.primeminutes.** and kotlin.**) under the
            // isolated .androidtest id, debug-signed, so a launch smoke on device catches R8 bugs
            // in our own code before a release (#9: R8 stripped WorkManager's Room constructor).
            // Not for instrumented tests.
            if (project.hasProperty("releaseSmoke")) {
                applicationIdSuffix = ".androidtest"
                manifestPlaceholders["appLabel"] = "Prime Minutes test"
                signingConfig = signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Newer java.* APIs (java.nio / java.time additions) desugared for older devices (minSdk 26).
        isCoreLibraryDesugaringEnabled = true
    }
    kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
    buildFeatures { compose = true; buildConfig = true }

    // Only libLiteRt.so is taken from the LiteRT AAR (no Java API, no GPU accelerator): the
    // mobile reader's engine links it, so it is packaged as a jniLib next to libprimeminutes-mfa.so.
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("litert/jni").get().asFile)
    // Launcher shortcuts name their package literally (Android resolves no @string there): the
    // isolated test builds override the file with their own id.
    if (project.hasProperty("isolatedTestId")) sourceSets["debug"].res.srcDir("src/testid/res")
    if (project.hasProperty("releaseSmoke")) sourceSets["release"].res.srcDir("src/testid/res")

    packaging {
        // c++_shared is provided once; avoid duplicate libc++_shared.so clashes.
        jniLibs.pickFirsts += "**/libc++_shared.so"
        // The app dlopen()s libLiteRt.so from jniLibs, so it must be a REAL extracted
        // file rather than a compressed APK entry.
        jniLibs.useLegacyPackaging = true
    }
}

dependencies {
    // NOTE: the com.google.ai.edge.litertlm:litertlm-android AAR was removed with Gemma 4.
    // The summarizer now runs on the app's own qwen35lite engine over the libLiteRt.so in
    // jniLibs; the LiteRT-LM runtime cannot supply a pre-packed XNNPACK weight cache and
    // cannot run a hybrid linear-attention graph, and it carried ~90 MB of native libs.
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    // Full Material icon set (Pause/Stop/Mic/Tune/GraphicEq/Volume…). R8 tree-shakes
    // unused icons, so release-APK impact is negligible. BOM supplies the version.
    implementation("androidx.compose.material:material-icons-extended")
    implementation(libs.kotlinx.coroutines.android)
    // M4: the daily background check for new podcast episodes.
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")

    testImplementation("junit:junit:4.13.2")
    // The platform's org.json is a throw-on-call stub in local unit tests, and the MOSS
    // tokenizer/detokenizer parse the model's vocab.json with it.
    testImplementation("org.json:json:20261213")
    // Robolectric: the library/queue persistence (files, SharedPreferences) tested on the JVM, in CI.
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("androidx.test:core:1.7.0")
    testImplementation("androidx.work:work-testing:2.12.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test:rules:1.7.0")
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    // Only under -PisolatedTestId: a suffixed application id makes the TEST package the one
    // Compose rules launch ComponentActivity from, which must therefore declare it. Applying
    // this unconditionally breaks the default (non-isolated) run instead: androidx.test then
    // resolves ComponentActivity against the test package even though targetPackage is the
    // unsuffixed app id, and every Compose test fails to launch its host activity.
    if (project.hasProperty("isolatedTestId")) {
        androidTestImplementation("androidx.compose.ui:ui-test-manifest")
    }
}

// The LiteRT runtime linked by the mobile reader engine (C CompiledModel API only;
// voxsumdroid-integration.md §13.1). Resolved as an artifact, never put on the classpath.
val litertAar = configurations.create("litertAar") { isTransitive = false }
dependencies { litertAar("com.google.ai.edge.litert:litert:$litertVersion@aar") }

// CPU only (2026-10-13): the GPU accelerator (libLiteRtClGlAccelerator.so, 3 MB) is not packaged.
// Sync, not Copy, so a build dir from before drops it too.
val extractLiteRt = tasks.register<Sync>("extractLiteRt") {
    from({ zipTree(litertAar.singleFile) }) {
        include("jni/arm64-v8a/libLiteRt.so", "jni/x86_64/libLiteRt.so")
        eachFile { path = path.removePrefix("jni/") }
        includeEmptyDirs = false
    }
    into(layout.buildDirectory.dir("litert/jni"))
}
tasks.matching { it.name.startsWith("configureCMake") || it.name.startsWith("buildCMake") || it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }
    .configureEach { dependsOn(extractLiteRt) }
