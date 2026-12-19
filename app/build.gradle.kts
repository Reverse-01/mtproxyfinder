plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// GitHub repository that publishes APK releases. The in-app updater reads it at
// build time; set it in gradle.properties or with -PupdateRepo=owner/repo.
// Empty means "no channel configured": the app says so instead of probing a
// guessed repository. This project has no git remote, so nothing can be detected.
val updateRepo = providers.gradleProperty("updateRepo").getOrElse("")

android {
    namespace = "app.mtproxyfinder"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.mtproxyfinder"
        minSdk = 24
        targetSdk = 34
        versionCode = 34
        versionName = "3.13"
        buildConfigField("String", "UPDATE_REPO", "\"$updateRepo\"")
    }

    // The published channel is signed by one certificate, and Android only installs
    // an update signed by the same key. A release built with another key could never
    // replace the installed app, so the release variant uses that same keystore.
    // Override the four properties for a channel with its own key.
    signingConfigs {
        create("channel") {
            storeFile = file(
                providers.gradleProperty("channelStoreFile").getOrElse(
                    "${System.getProperty("user.home")}/.android/debug.keystore",
                ),
            )
            storePassword = providers.gradleProperty("channelStorePassword").getOrElse("android")
            keyAlias = providers.gradleProperty("channelKeyAlias").getOrElse("androiddebugkey")
            keyPassword = providers.gradleProperty("channelKeyPassword").getOrElse("android")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("channel")
            // AGP 8.3+ writes META-INF/version-control-info.textproto with the git
            // revision and the absolute checkout path, so a build from a git working
            // copy, a `git archive` export and another directory produce different
            // APKs from one commit. Emptying it is what lets a third party rebuild
            // the published bytes; the release tag already pins the revision.
            vcsInfo.include = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    // AGP writes a dependency-metadata block (id 0x504b4453) into the APK Signing
    // Block, encrypted with a key Google Play supplies, so two builds of identical
    // inputs still differ there. This channel is served from GitHub releases, not
    // Play, so the block buys nothing and its absence makes the signed APK
    // byte-for-byte reproducible. The bundle keeps it for a future Play upload.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    // Static-analysis gate. Security and correctness checks are errors, so a
    // regression fails `lintRelease` instead of scrolling past as a warning.
    // Presentation-only checks (text sizes, view depth, dependency versions) stay
    // warnings: fixing them would restyle the app rather than harden it.
    lint {
        abortOnError = true
        checkReleaseBuilds = true
        error += listOf(
            "GetInstance",
            "StaticFieldLeak",
            "TrustAllX509TrustManager",
            "ExportedReceiver",
            "ExportedService",
            "GrantAllUris",
            "UnsafeIntentLaunch",
            "MutableImplicitPendingIntent",
            "InsecureBaseConfiguration",
            "JavascriptInterface",
            "SetJavaScriptEnabled",
            "UnspecifiedImmutableFlag",
            "MissingPermission",
        )
    }
}

// Real-network probe for the in-app updater. Deliberately NOT a test: the unit
// suite stays offline and skips nothing. Writes build/live-update-report.txt.
//   ./gradlew :app:githubUpdateProbe -PprobeRepos="owner/repo@2.4,termux/termux-app@0.1"
tasks.register<JavaExec>("githubUpdateProbe") {
    group = "verification"
    description = "Runs the real GitHub update client and records build/live-update-report.txt"
    dependsOn("compileDebugUnitTestKotlin")
    classpath = files(tasks.named<Test>("testDebugUnitTest").map { it.classpath })
    mainClass.set("app.mtproxyfinder.UpdateProbeKt")
    args(
        providers.gradleProperty("probeRepos")
            .getOrElse("@2.4")
            .split(',')
            .map(String::trim)
            .filter(String::isNotEmpty),
    )
    standardOutput = System.out
}

// Same probe, but executed from the release variant's compiled classes and
// BuildConfig. This is the configuration that ships, so its update decision is
// the one that matters. Writes build/live-update-report.txt as well.
//   ./gradlew :app:githubUpdateProbeRelease -PprobeRepos="Reverse-01/mtproxyfinder@2.6:17"
tasks.register<JavaExec>("githubUpdateProbeRelease") {
    group = "verification"
    description = "Runs the update client from the release variant and records the decision"
    dependsOn("compileReleaseUnitTestKotlin")
    classpath = files(tasks.named<Test>("testReleaseUnitTest").map { it.classpath })
    mainClass.set("app.mtproxyfinder.UpdateProbeKt")
    args(
        providers.gradleProperty("probeRepos")
            .getOrElse("@2.4")
            .split(',')
            .map(String::trim)
            .filter(String::isNotEmpty),
    )
    standardOutput = System.out
}

// The live probe hits real public proxies, so it only runs on demand:
//   ./gradlew testDebugUnitTest -PliveProbe=true --tests '*LiveMtProtoProbeTest'
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    systemProperty("live.probe", providers.gradleProperty("liveProbe").getOrElse("false"))
    // Robolectric downloads its android-all runtime outside Gradle; use the mirror
    // because Central rate-limits this host.
    systemProperty(
        "robolectric.dependency.repo.url",
        "https://maven-central.storage-download.googleapis.com/maven2/",
    )
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.4")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.13")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
