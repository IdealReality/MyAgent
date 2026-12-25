import com.android.build.api.dsl.Packaging
import com.android.build.api.variant.HasHostTestsBuilder
import com.android.build.api.variant.HostTestBuilder
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// `checkReleaseBuilds` (a.k.a. the lintVital pass) drags a
// `lintVitalAnalyzeRelease` run into every library subproject plus the app's
// own lintVital — measured at ~3.5 min of a ~13 min pipeline. It is the
// fast-iteration CI builds (feat/** pushes) that opt out with -PskipLintVital;
// master pushes and pull requests keep it as the release gate. `./gradlew lint`
// runs the full report locally.
val skipLintVital = providers.gradleProperty("skipLintVital").isPresent

android {
    namespace = "me.rerere.myagent"
    // 与库模块同步到 37.2（upstream 619fe7c75 改了 AndroidLibraryConventionPlugin，
    // 本仓 app 仍写 37.0，checkDebugAarMetadata 会因 :ai/:search 等库要求 37.2 失败）
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "com.myagent.app"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    splits {
        abi {
            // AppBundle tasks usually contain "bundle" in their name
            //noinspection WrongGradleMethod
            val isBuildingBundle = gradle.startParameter.taskNames.any { it.lowercase().contains("bundle") }
            isEnable = !isBuildingBundle
            reset()
            include("arm64-v8a", "x86_64")
            isUniversalApk = true
        }
    }

    signingConfigs {
        create("release") {
            val localProperties = Properties()
            val localPropertiesFile = rootProject.file("local.properties")

            if (localPropertiesFile.exists()) {
                localProperties.load(FileInputStream(localPropertiesFile))

                val storeFilePath = localProperties.getProperty("storeFile")
                val storePasswordValue = localProperties.getProperty("storePassword")
                val keyAliasValue = localProperties.getProperty("keyAlias")
                val keyPasswordValue = localProperties.getProperty("keyPassword")

                if (storeFilePath != null && storePasswordValue != null &&
                    keyAliasValue != null && keyPasswordValue != null
                ) {
                    storeFile = file(storeFilePath)
                    storePassword = storePasswordValue
                    keyAlias = keyAliasValue
                    keyPassword = keyPasswordValue
                } else {
                    val missing = buildList {
                        if (storeFilePath == null) add("storeFile")
                        if (storePasswordValue == null) add("storePassword")
                        if (keyAliasValue == null) add("keyAlias")
                        if (keyPasswordValue == null) add("keyPassword")
                    }
                    logger.warn("Signing config: local.properties is missing $missing, release build will be unsigned")
                }
            } else {
                logger.warn("Signing config: local.properties not found, release build will be unsigned")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            optimization {
                enable = true
            }
            buildConfigField("String", "VERSION_NAME", "\"${android.defaultConfig.versionName}\"")
            buildConfigField("String", "VERSION_CODE", "\"${android.defaultConfig.versionCode}\"")
        }
        debug {
            signingConfig = signingConfigs.getByName("release")
            buildConfigField("String", "VERSION_NAME", "\"${android.defaultConfig.versionName}\"")
            buildConfigField("String", "VERSION_CODE", "\"${android.defaultConfig.versionCode}\"")
        }
        // Shipping variant for My Agent. Turns on the same
        // release-grade R8 + (AGP 9) optimized resource shrinking as `release`
        // — the keep rules live in src/main/keepRules/myagent.keep.
        // All three build types share applicationId com.myagent.app and the
        // same signing key, so any variant overwrites any other in place
        // without losing app data. Debug builds stay unoptimized for
        // day-to-day iteration.
        create("pure") {
            signingConfig = signingConfigs.getByName("release")
            // The library subprojects (:ai, :local-llm, :llama-cpp, …) only
            // publish debug/release variants, so "pure" resolves to their
            // release variant.
            matchingFallbacks += listOf("release")
            optimization {
                enable = true
            }
            buildConfigField("String", "VERSION_NAME", "\"${android.defaultConfig.versionName}\"")
            buildConfigField("String", "VERSION_CODE", "\"${android.defaultConfig.versionCode}\"")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
        // agent-keyboard IPC (IKeyboardApi.aidl + EditorInfoBundle.aidl) and the Shizuku
        // user service (IShizukuUserService.aidl) both live in src/main/aidl.
        aidl = true
    }
    sourceSets {
        getByName("androidTest").assets.directories.add("$projectDir/schemas")
    }
    androidResources {
        generateLocaleConfig = true
    }
    testOptions {
        // Plain JVM unit tests hit android.util.Log in code paths that are only reachable
        // with real payloads (e.g. the per-entry provider decode logs the skipped row).
        // Without this every such call throws "Method w in android.util.Log not mocked",
        // which hides the behaviour under test instead of testing it.
        unitTests.isReturnDefaultValues = true
        // RemoteCodeIntegrationTest drives a real SSH host (clangd / debugpy over ssh). It needs a
        // reachable machine, and the debug + pure variants running in parallel fight over the same
        // session: the probe then hangs inside JSch until JUnit's 240s timeout kills it. Excluded
        // from the default run; use -Pmyagent.it.run=true when you want it.
        unitTests.all { test ->
            if (project.findProperty("myagent.it.run") != "true") {
                test.exclude("**/RemoteCodeIntegrationTest*")
            }
        }
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
            pickFirsts += "lib/*/libtermux.so"
        }
    }
    lint {
        // FullBackupContent insists every <exclude> path lives under a previously
        // <include>'d root. Our backup_rules.xml + data_extraction_rules.xml use
        // include="upload/" + explicit excludes for databases / sharedpref /
        // datastore/ / known_hosts / browser-profile/ / local-models/ as
        // belt-and-suspenders defence: if anyone later adds a broader <include>
        // (e.g. domain="root"), the excludes still keep credentials and
        // multi-GB local LLM weights off the cloud-backup path. Lint reads that
        // pattern as redundant; the runtime accepts it. Keep the rules; mute
        // the check.
        disable.add("FullBackupContent")
        // Missing translations are a content gap, not a defect: an absent key falls back to
        // values/strings.xml at runtime, and per-locale coverage is tracked by locale-tui.
        // Left enabled it reports ~1900 findings and turns every lint run red.
        disable.add("MissingTranslation")
        // Reading resources through LocalContext.current works but does not recompose on a
        // configuration change; stringResource/LocalResources is the correct call. 81 existing
        // call sites predate that guidance, so report it instead of failing every lint run.
        warning += "LocalContextGetResourceValueCall"

        // --- Rules this project deliberately does not chase ------------------------------
        // Dependency upgrades (47 + 20 + 1 findings): bumping Kotlin/Compose/AGP needs its own
        // verification pass, not a drive-by edit.
        disable.add("NewerVersionAvailable")
        disable.add("GradleDependency")
        disable.add("AndroidGradlePluginVersion")
        // Typography: every "-" in a string gets flagged, but the strings carry model names,
        // version numbers and URLs where an en dash would be wrong. The 158 ellipses were fixed.
        disable.add("TypographyDashes")
        // Composable naming (94) is style: renaming public composables and every call site.
        disable.add("ComposableNaming")
        // PluralsCandidate (67) needs plural resources plus pluralStringResource per call site —
        // a migration, not a fix; the English text reads correctly today.
        disable.add("PluralsCandidate")
        // InlinedApi: the referenced constants are compile-time inlined ints, no runtime call.
        disable.add("InlinedApi")
        // SdCardPath: these literals are path whitelist/alias entries (/sdcard, /data), so the
        // literal is the point.
        disable.add("SdCardPath")
        // StaticFieldLeak: the flagged ViewModels receive the application context from Koin;
        // lint cannot tell that apart from an Activity reference.
        disable.add("StaticFieldLeak")
        // UseKtx: purely stylistic (String.toUri vs Uri.parse), no behaviour difference.
        disable.add("UseKtx")
        // BatteryLife: REQUEST_IGNORE_BATTERY_OPTIMIZATIONS is required for the on-device agent
        // to survive Doze; this build is not Play-distributed.
        disable.add("BatteryLife")
        // Recycle: both call sites hand the stream to a repository or a use{} block that closes
        // it; lint cannot follow the ownership transfer.
        disable.add("Recycle")
        // Product surfaces (plugin panels, HTML preview, the browser) are WebViews with JS on by
        // design; the sandboxing lives in each caller, not in the WebSettings call.
        disable.add("SetJavaScriptEnabled")
        // RtlHardcoded: Compose's TextAlign.Left/Right are absolute by definition, so mapping them
        // to Gravity.LEFT/RIGHT (ViewText) is correct, not a hardcoded-direction bug.
        disable.add("RtlHardcoded")
        // Deliberate reflection: DatabaseUtil sizes the cursor window, SelfPatch rewrites its own
        // class loader path.
        disable.add("DiscouragedPrivateApi")
        // UnusedAttribute: canTakeScreenshot / game-mode attributes are read only on newer API
        // levels and are ignored harmlessly below them.
        disable.add("UnusedAttribute")
        // VisibleForTests on test-only helpers is the intended annotation.
        disable.add("VisibleForTests")
        // Aligned16KB flags the prebuilt libtermux.so inside the terminal-emulator AAR; it is not
        // rebuilt from this repository.
        disable.add("Aligned16KB")
        // Typos: the remaining hits are `us-central1` (a GCP region name) and similar technical
        // identifiers, not misspellings.
        disable.add("Typos")
        // See skipLintVital above: the fast CI lane turns the release-build lint
        // pass off, everything else keeps it on.
        checkReleaseBuilds = !skipLintVital
    }
    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions.optIn.add("androidx.compose.material3.ExperimentalMaterial3Api")
        compilerOptions.optIn.add("androidx.compose.material3.ExperimentalMaterial3ExpressiveApi")
        compilerOptions.optIn.add("androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi")
        compilerOptions.optIn.add("androidx.compose.animation.ExperimentalAnimationApi")
        compilerOptions.optIn.add("androidx.compose.animation.ExperimentalSharedTransitionApi")
        compilerOptions.optIn.add("androidx.compose.foundation.ExperimentalFoundationApi")
        compilerOptions.optIn.add("androidx.compose.foundation.layout.ExperimentalLayoutApi")
        compilerOptions.optIn.add("kotlin.uuid.ExperimentalUuidApi")
        compilerOptions.optIn.add("kotlin.time.ExperimentalTime")
        compilerOptions.optIn.add("kotlinx.coroutines.ExperimentalCoroutinesApi")
        // ExperimentalNavigation3Api was renamed/removed in newer navigation3 — opt-in is
        // no longer required and the marker class no longer exists in the runtime artifact.
    }
}

// AGP 9 only creates a JVM unit-test task for the default tested build type
// (debug): `unitTestEnabled` / `enableUnitTest` are gone, and a non-default
// build type has to opt in through the host-tests API. CI ships `pure`, so run
// the unit tests against that same variant — which also means the debug variant
// (and its own copy of the llama.cpp native libs) is never built in CI.
androidComponents {
    beforeVariants(selector().withBuildType("pure")) { variantBuilder ->
        (variantBuilder as? HasHostTestsBuilder)
            ?.hostTests
            ?.get(HostTestBuilder.UNIT_TEST_TYPE)
            ?.let { it.enable = true }
    }
}

composeCompiler {
    stabilityConfigurationFiles.add(
        project.layout.projectDirectory.file("compose_compiler_config.conf")
    )
    // 性能诊断用，默认关闭：`./gradlew :app:compilePureKotlin -PcomposeMetrics`
    // 会在 app/build/compose-metrics 与 app/build/compose-reports 下产出
    // 「哪些 Composable 不可跳过 / 哪些参数被判定为 unstable」的完整报告。
    if (providers.gradleProperty("composeMetrics").isPresent) {
        metricsDestination.set(layout.buildDirectory.dir("compose-metrics"))
        reportsDestination.set(layout.buildDirectory.dir("compose-reports"))
    }
}

tasks.register("buildAll") {
    dependsOn("assembleRelease", "bundleRelease")
    description = "Build both APK and AAB"
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.webkit)
    implementation(libs.termux.terminal.view)
    implementation(libs.guava.listenablefuture)

    // Compose
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material3.adaptive)
    implementation(libs.androidx.material3.adaptive.layout)

    // Vico — Compose-native charts for the statistics page.
    implementation(libs.vico.compose.m3)

    // Navigation 3
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.material3.adaptive.navigation3)


    // DataStore
    implementation(libs.androidx.datastore.preferences)

    // Image metadata extractor
    // https://github.com/drewnoakes/metadata-extractor
    implementation(libs.metadata.extractor)

    // Haze (background blur and glass)
    implementation(libs.haze)
    implementation(libs.haze.blur)
    implementation(libs.haze.blur.material3)
    implementation(libs.haze.glass)
    implementation(libs.haze.glass.material3)

    // koin
    implementation(platform(libs.koin.bom))
    implementation(libs.koin.android)
    implementation(libs.koin.compose)
    implementation(libs.koin.androidx.workmanager)

    // jetbrains markdown parser
    implementation(libs.jetbrains.markdown)

    // okhttp
    implementation(libs.okhttp)
    implementation(libs.okhttp.sse)
    implementation(libs.retrofit)
    implementation(libs.retrofit.serialization.json)

    // ktor client
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)

    // ucrop
    implementation(libs.ucrop)

    // pebble (template engine)
    implementation(libs.pebble)

    // java-diff-utils (unified diff)
    implementation(libs.diffutils)

    // coil
    implementation(libs.coil.compose)
    implementation(libs.coil.gif)
    implementation(libs.coil.okhttp)
    implementation(libs.coil.svg)
    implementation(libs.coil.cache.control)

    // serialization
    implementation(libs.kotlinx.serialization.json)

    // YAML front matter
    implementation(libs.snakeyaml)

    // zxing
    implementation(libs.zxing.core)

    // quickie (qrcode scanner)
    implementation(libs.quickie.bundled)
    implementation(libs.barcode.scanning)
    implementation(libs.androidx.camera.core)

    // Room
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.room.paging)
    ksp(libs.androidx.room.compiler)

    // Paging3
    implementation(libs.androidx.paging.runtime)
    implementation(libs.androidx.paging.compose)

    // Apache Commons Text
    implementation(libs.commons.text)

    // Toast (Sonner)
    implementation(libs.sonner)

    // Reorderable (https://github.com/Calvin-LL/Reorderable/)
    implementation(libs.reorderable)

    // lucide icons
    implementation(libs.lucide.icons)
    implementation(libs.huge.icons)

    // image viewer
    implementation(libs.image.viewer)

    // JLatexMath
    // https://github.com/rikkahub/jlatexmath-android
    implementation(libs.jlatexmath)
    implementation(libs.jlatexmath.font.greek)
    implementation(libs.jlatexmath.font.cyrillic)

    // mcp
    implementation(libs.modelcontextprotocol.kotlin.sdk)

    // jmDNS (mDNS/Bonjour for .local hostname)
    implementation(libs.jmdns)

    // SLF4J Android binding — routes Ktor/SLF4J logs to logcat
    implementation(libs.slf4j.api)
    implementation(libs.slf4j.android)

    // sqlite-android (requery SQLite for Android)
    implementation(libs.sqlite.android)

    // Google Play Services Location (FusedLocationProvider)
    implementation(libs.play.services.location)
    // kotlinx.coroutines.tasks.await for Task<*> (was previously transitive via Firebase)
    implementation(libs.kotlinx.coroutines.play.services)

    // AndroidX Biometric (BiometricPrompt)
    implementation(libs.androidx.biometric)

    // AndroidX Media — MediaSessionCompat, MediaButtonReceiver, NotificationCompat.MediaStyle
    implementation(libs.androidx.media)

    // AndroidX DocumentFile — Phase 25 SAF tree traversal for the ExternalStorage tools
    // (USB / SD / Downloads / cloud DocumentsProvider access via persisted tree grants).
    implementation(libs.androidx.documentfile)

    // modules
    implementation(project(":ai"))
    implementation(project(":local-llm"))
    implementation(project(":llama-cpp"))
    implementation(project(":web"))
    implementation(project(":document"))
    implementation(project(":highlight"))
    implementation(project(":search"))
    implementation(project(":speech"))
    implementation(project(":common"))
    implementation(project(":material3"))
    implementation(project(":workspace"))
    implementation(project(":vm"))
    implementation(project(":oauth"))
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.jar", "*.aar"))))
    implementation(kotlin("reflect"))

    // SSH client (Mwiede fork — maintained, Android-friendly)
    implementation(libs.jsch)

    // Cron utilities (expression parsing & validation)
    implementation(libs.cron.utils)

    // Shizuku client — lets shizuku_exec run a shell command with the shell UID's
    // privileges without root. :api is the client SDK; :provider ships ShizukuProvider,
    // the ContentProvider that receives the binder from the Shizuku app.
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    // tests
    testImplementation(libs.junit)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.cio)
    testImplementation(libs.ktor.client.content.negotiation)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    androidTestImplementation(libs.androidx.room.testing)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}
