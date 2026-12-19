import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// 鍵はリポジトリの外に置く。設定のない配布先のビルドは未署名とする。
val local = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.reader(Charsets.UTF_8)?.use { load(it) }
}

// ストア向けとアプリ内で、同じ版のプライバシーポリシーを使う。
val privacyAssets = layout.buildDirectory.dir("generated/privacyAssets")
val copyPrivacyPolicy = tasks.register<Sync>("copyPrivacyPolicy") {
    from(rootProject.file("PRIVACY.md"))
    into(privacyAssets)
}
tasks.named("preBuild") { dependsOn(copyPrivacyPolicy) }

android {
    sourceSets.getByName("main").assets.srcDir(privacyAssets)
    namespace = "app.plamotranslate"
    compileSdk = 36
    // ネイティブライブラリのビルドと同じNDKで、配布APKのデバッグ情報を除去する。
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "app.plamotranslate"
        minSdk = 33  // 性能ヒント（APerformanceHint）がAPI 33から
        targetSdk = 36
        ndk {
            abiFilters += "arm64-v8a"
        }
    }
    signingConfigs {
        for ((name, property) in mapOf("release" to "plamo.keystore", "upload" to "plamo.uploadKeystore")) {
            val path = local.getProperty(property)?.takeIf { it.isNotBlank() } ?: continue
            val file = File(path)
            val key = Properties().apply { file.inputStream().use { load(it) } }
            create(name) {
                storeFile = file.resolveSibling(key.getProperty("storeFile"))
                storePassword = key.getProperty("storePassword")
                keyAlias = key.getProperty("keyAlias")
                keyPassword = key.getProperty("keyPassword")
            }
        }
    }
    // 移行中の配布先を、デバッグ・リリースの区分から独立させる。
    flavorDimensions += "distribution"
    productFlavors {
        create("github") {
            dimension = "distribution"
            versionCode = 55
            versionName = "0.14.7"
            signingConfig = signingConfigs.findByName("release")
        }
        create("play") {
            dimension = "distribution"
            // 56・57は配布済みベータ、58は移行案内用APKに確保する。
            versionCode = 59
            versionName = "1.0.0-beta.1+review.2"
            signingConfig = signingConfigs.findByName("upload")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
        }
        debug {
            // 配った版が入っている端末に、データとモデルを残したままデバッグ版を上書きするとき（録音のリプレイなど）だけ、
            // 配布の鍵で署名する（-Pplamo.debugWithReleaseKey。docs/手順/開発環境.md「会話の録音をリプレイする」）
            if (project.hasProperty("plamo.debugWithReleaseKey")) signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
    testOptions {
        // 単体テストでは android.util.Log などを何もしない形で動かす（ModelDownloadsTest）
        unitTests.isReturnDefaultValues = true
    }
    packaging {
        jniLibs {
            // リンク用に作ったOpenCLローダーは同梱しない。実行時は端末のドライバー（/vendor/lib64/libOpenCL.so）を使う
            excludes += "**/libOpenCL.so"
            // sherpa-onnxのAARはx86用だけONNX Runtimeを別ファイルで持ち、onnxruntime-android（漫画用OCRと、
            // ECAPA-TDNN の言語の識別（core-asr）が使う）の libonnxruntime.so と名前がぶつかる。
            // 同梱するのはarm64だけ（abiFilters）なので、x86の分は使わない
            excludes += "lib/x86/libonnxruntime.so"
            // llama.cppのバックエンド（libggml-opencl.so、libggml-cpu-*.so）は、実行時にフォルダーを探して読み込む。
            // APKの中に圧縮せず置く既定の形だとファイルとして見えないので、インストール時に展開させる
            useLegacyPackaging = true
        }
    }
}

androidComponents {
    // 既存のGitHub版を評価用に上書きする指定はPlay版には適用しない。
    if (project.hasProperty("plamo.debugWithReleaseKey")) {
        beforeVariants(selector().withName("playDebug")) { it.enable = false }
    }
    onVariants(selector().withFlavor("distribution" to "play")) { variant ->
        // Playが生成する分割APKでもllama.cppのバックエンドを展開する。
        variant.packaging.jniLibs.useLegacyPackagingFromBundle.set(true)
    }
}

dependencies {
    implementation(project(":core-llm"))
    implementation(project(":core-log"))
    implementation(project(":core-ocr"))
    implementation(project(":core-asr"))
    implementation(project(":core-tts"))
    // core-asr・core-tts が使うsherpa-onnxのAAR。ライブラリモジュールはローカルAARを同梱できないので、ここで同梱する
    implementation(files(rootProject.file("third_party/sherpa-onnx/sherpa-onnx-static-link-onnxruntime-${libs.versions.sherpa.onnx.get()}.aar")))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
}

// JDK 21で動かし、Java 17相当のバイトコードを出す（JDK 17は入れていない）
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
