import com.google.protobuf.gradle.id

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    // Firebase Analytics (v1.13.1): reads app/google-services.json
    // (Firebase project litetube-4e2d1, GA property "LiteTube").
    id("com.google.gms.google-services")
    // SABR playback (Phase 2, v1.14.0): generates the Java protobuf classes
    // for app/src/main/proto/ (LibreTube .proto files). See the `protobuf`
    // block at the bottom of this file.
    id("com.google.protobuf")
}

android {
    namespace = "com.litetube.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.litetube.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 73
        versionName = "1.15.41"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Release signing reads from environment variables so no key material
    // ever lands in git. CI restores the keystore from GitHub secrets (see
    // the update hub GUIDE.md); local release builds need a release.keystore
    // file or KEYSTORE_PATH set, otherwise signing fails at package time.
    // Keep the keystore forever: Android refuses to update an app signed
    // with a different key.
    signingConfigs {
        create("release") {
            storeFile = file(System.getenv("KEYSTORE_PATH") ?: "release.keystore")
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            // R8/minify stays OFF for v1 on purpose: NewPipeExtractor does heavy
            // reflective parsing and Media3 keeps many entry points; shrinking
            // without a proven keep-rules set is the fastest way to break
            // extraction on low-end TV boxes. Enable it only after a full
            // release-test pass with a matching proguard-rules.pro.
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        // Required for BuildConfig.VERSION_CODE, used by UpdateManager.
        // AGP 8 does not generate BuildConfig otherwise.
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Required for NewPipeExtractor on minSdk < 33: the extractor uses
        // java.nio APIs that only exist on old devices through desugaring.
        // The _nio artifact (not the plain one) is what the extractor needs.
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

// (v1.13.13) The PipePipe fork extractor pulls OkHttp 5.4.0, whose
// okhttp-android AAR requires compileSdk 36 (the app uses 34) and
// fails the build. The fork only uses okhttp3.Call / ResponseBody /
// HttpUrl, all stable since 4.x, so pin OkHttp back to the app's
// 4.12.0. This drops okhttp-android:5.4.0 from the graph entirely.
configurations.all {
    resolutionStrategy {
        force("com.squareup.okhttp3:okhttp:4.12.0")
    }
}

dependencies {
    // AndroidX core + lifecycle (lifecycleScope for MainActivity).
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.0")
    // Search results list (not pulled in transitively by appcompat).
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // BottomSheetDialog for the download quality sheet (v1.12.0).
    implementation("com.google.android.material:material:1.12.0")

    // Kotlin coroutines.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // HTTP client: used by the NewPipeExtractor Downloader implementation
    // and by the MediaStore download path (API 29+).
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // AndroidX Media3 (ExoPlayer). All Media3 artifacts MUST share one version.
    val media3Version = "1.3.1"
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-ui:$media3Version")
    implementation("androidx.media3:media3-exoplayer-dash:$media3Version")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Version")
    // MediaSession for background audio (v1.13.0, §1): the PlaybackService
    // owns the player while "Play as Music" is active. Same version as
    // the other Media3 artifacts.
    implementation("androidx.media3:media3-session:$media3Version")
    // OkHttp-backed data source so stream URLs can carry a User-Agent header.
    implementation("androidx.media3:media3-datasource-okhttp:$media3Version")
    implementation("androidx.media3:media3-datasource:$media3Version")

    // WorkManager for the download queue (v1.13.0, §5): sequential
    // one-file-at-a-time downloads that survive the app being killed,
    // with pause/resume and automatic retry. No Room: the queue lives
    // in SharedPreferences like the search/watch history.
    implementation("androidx.work:work-runtime-ktx:2.9.0")

    // NewPipeExtractor: client-side stream resolution, no proxy, no server.
    // (v1.13.13, tv_samsung test) Swapped to the PipePipe fork extractor:
    // upstream v0.27.1 has no player-client switch and YouTube is
    // retiring its VISIONOS client. Pinned to the v5.6.2-era commit
    // 60fbf00e (3 Dec 2026) — the fork has no tags, so pin the full SHA.
    // JitPack coordinate: com.github.InfinityLoop1308.PipePipeExtractor.
    implementation("com.github.waseemchuhan676-spec.PipePipeExtractor:extractor:d949debb947030ebad4e0af314b599768732ab34")

    // SABR playback (Phase 2, v1.14.0): runtime for the `lite` protobuf code
    // generated from app/src/main/proto/. This is the SAME artifact and
    // version the PipePipe fork extractor already pulls in transitively
    // (protobuf-java:4.35.1), declared here explicitly so the generated code
    // does not depend on a transitive version. Do NOT add
    // protobuf-javalite / protobuf-kotlin-lite: protobuf-java already
    // contains the lite runtime classes (GeneratedMessageLite, MessageLite,
    // ...), so adding javalite would put duplicate
    // com.google.protobuf.* classes on the classpath and fail the build
    // at dex time. protoc is pinned to 4.35.1 below to match this runtime
    // exactly (LibreTube uses 4.33.5; the .proto files compile identically).
    implementation("com.google.protobuf:protobuf-java:4.35.1")

    // SABR playback (Phase 2, v1.14.2): Brotli decoder for SABR media
    // segments the server sends with MediaHeader.compression_algorithm
    // = BROTLI (2). Same artifact + version the PipePipe fork extractor
    // already uses (its SabrMediaSegmentCollector.maybeDecompress).
    // GZIP needs no dependency (java.util.zip). Without this, a
    // brotli-compressed segment could not be decoded at all.
    implementation("org.brotli:dec:0.1.2")

    // Firebase Analytics (v1.13.1): GA property "LiteTube" (566184068),
    // Firebase project litetube-4e2d1. No code changes needed — Analytics
    // auto-initialises via the google-services plugin + FirebaseInitProvider.
    // BoM pins all Firebase artifacts to one tested version set.
    // Pinned to 33.16.0 (last BoM whose firebase-analytics is minSdk 21):
    // BoM 35.x maps analytics 24.0.0 (minSdk 24) and BoM 34.x maps
    // analytics 23.x with minSdk-23 transitive deps — both broke the
    // manifest merge on the app's old minSdk 21. minSdk is now 24
    // (hybrid SABR + yt-dlp, 7 Dec 2026), so the pin can be revisited —
    // but do NOT raise the BoM without testing.
    implementation(platform("com.google.firebase:firebase-bom:33.16.0"))
    implementation("com.google.firebase:firebase-analytics")

    // Desugaring runtime for minSdk 24 (see compileOptions note above).
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.0.4")

    // Unit tests for the SABR parser (UmpParserTest, CompositeBufferTest).
    testImplementation("junit:junit:4.13.2")
}

// SABR playback (Phase 2, v1.14.0): generate `lite` Java from the LibreTube
// .proto files, exactly as LibreTube does (its Kotlin plugin is commented
// out upstream too — the ported code uses only the Java API, so no Kotlin
// protobuf runtime is needed). protoc 4.35.1 matches the protobuf-java
// runtime declared above.
protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:4.35.1"
    }
    generateProtoTasks {
        all().forEach { task ->
            task.plugins {
                id("java") {
                    option("lite")
                }
            }
        }
    }
}

