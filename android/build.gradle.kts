import java.security.MessageDigest
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import com.android.build.api.variant.FilterConfiguration

plugins {
    id("com.google.gms.google-services")
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.drdisagree.teledrive"
    testBuildType = if (providers.gradleProperty("cloudTests").orNull == "true") "cloudQa" else "debug"
    compileSdk {
        version = release(37)
    }

    // Both languages must remain available for an offline language change.
    bundle { language { enableSplit = false } }
    androidResources { localeFilters += setOf("en", "iw", "he") }

    defaultConfig {
        applicationId = "com.menis10tec.w2t"
        minSdk = 30
        targetSdk = 37
        versionCode = libs.versions.appVersionCode.get().toInt()
        versionName = libs.versions.appVersion.get()

        buildConfigField("boolean", "CLOUD_ENABLED", "false")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    val splitAbis = providers.gradleProperty("splitAbis").orNull?.toBoolean() ?: true
    val targetAbi = (providers.gradleProperty("abi").orNull
        ?: providers.gradleProperty("android.injected.build.abi").orNull)
        ?.substringBefore(',')
        ?.takeIf { it.isNotBlank() }

    splits {
        abi {
            isEnable = splitAbis || targetAbi != null
            reset()
            if (targetAbi != null) {
                include(targetAbi)
            } else {
                include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
            }
            isUniversalApk = splitAbis && targetAbi == null
        }
    }

    signingConfigs.getByName("debug") {
        storeFile = file(System.getProperty("user.home") + "/.w2t/debug.keystore")
    }
    buildTypes {
        debug { applicationIdSuffix = ".qa" }
        create("cloudQa") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".qa.cloud"
            versionNameSuffix = "-cloud-qa"
            buildConfigField("boolean", "CLOUD_ENABLED", "true")
            matchingFallbacks += listOf("debug")
        }
        release {
            buildConfigField("boolean", "CLOUD_ENABLED", "true")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )

        }
        create("review") {
            initWith(getByName("release"))
            buildConfigField("boolean", "CLOUD_ENABLED", "false")
            applicationIdSuffix = ".qa"
            matchingFallbacks += listOf("release")
        }
    }
    // Debug and QA must never contact the production Firebase project.
    listOf("debug", "cloudQa", "review").forEach {
        sourceSets.getByName(it).kotlin.srcDir("src/disabledGoogle/java")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        // Match the compressed APK distribution used for 0.1.3. Keep the default
        // packaging for development and Play builds.
        val compactApk = providers.gradleProperty("w2tCompactApk").orNull == "true"
        jniLibs.useLegacyPackaging = compactApk
        if (compactApk) dex.useLegacyPackaging = true
    }
}

@Suppress("UnstableApiUsage")
androidComponents {
    onVariants { variant ->
        if (variant.buildType !in setOf("cloudQa", "release")) variant.packaging.jniLibs.excludes.add("**/libtdjni.so")
        variant.outputs.forEach { output ->
            val abi = output.filters
                .find { it.filterType == FilterConfiguration.FilterType.ABI }
                ?.identifier
                ?: "universal"
            val extension = output.outputFileName.get().substringAfterLast('.')
            output.outputFileName.set(
                output.versionName.map { version ->
                    "${rootProject.name}-$version-$abi-${variant.buildType}.$extension"
                }
            )
        }
    }
}

tasks.matching { it.name.endsWith("GoogleServices") && it.name != "processReleaseGoogleServices" }
    .configureEach { enabled = false }

dependencies {
    add("releaseImplementation", platform("com.google.firebase:firebase-bom:35.3.0"))
    add("releaseImplementation", "com.google.firebase:firebase-auth")
    add("releaseImplementation", "com.google.firebase:firebase-firestore")
    add("releaseImplementation", "androidx.credentials:credentials:1.6.0")
    add("releaseImplementation", "androidx.credentials:credentials-play-services-auth:1.6.0")
    add("releaseImplementation", "com.google.android.libraries.identity.googleid:googleid:1.2.1")
    add("releaseImplementation", "org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.11.0")

    implementation(project(":shared"))
    implementation(project(":ui"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.google.android.material)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.material3.adaptive)
    implementation(libs.androidx.compose.material3.adaptive.navigation.suite)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.service)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(platform(libs.koin.bom))
    implementation(libs.koin.android)
    implementation(libs.koin.compose.viewmodel)
    implementation(libs.koin.androidx.workmanager)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.room.paging)

    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.paging.runtime)

    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.datasource)
    if (providers.gradleProperty("withFfmpegDecoder").isPresent) {
        implementation(libs.androidx.media3.decoder.ffmpeg)
    }

    implementation(libs.coil.compose)
    implementation(libs.coil.video)
    implementation(libs.telephoto.zoomable.coil)

    implementation(libs.androidx.biometric)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.exifinterface)
    implementation(libs.zip4j)
    implementation(libs.zxing.core)
    implementation(libs.tdlib)

    testImplementation(libs.junit)
    testImplementation(libs.koin.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    testImplementation(libs.androidx.room.testing)
    testImplementation("org.json:json:20240303")

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.work.testing)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    add("cloudQaImplementation", libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

// Keep the approved W2T cloud, speech bubble and bookmark on Android 11+, round launchers
// and Android 13 themed launchers. Update the digest only after approving a new icon family.
val verifyW2tReleaseIcon = tasks.register("verifyW2tReleaseIcon") {
    group = "verification"
    val artwork = fileTree("src/main/res") { include("*/ic_w2t*") }
    val overrides = fileTree("src/release/res") { include("*/ic_w2t*") }
    val manifests = files("src/main/AndroidManifest.xml", "src/release/AndroidManifest.xml")
    inputs.files(artwork, overrides, manifests)
    doLast {
        val sha = MessageDigest.getInstance("SHA-256")
        check(overrides.isEmpty) { "Unexpected release override of W2T artwork" }
        artwork.files.sortedWith(compareBy({ it.parentFile.name }, { it.name })).forEach {
            sha.update((it.parentFile.name + "/" + it.name).toByteArray())
            sha.update(it.readBytes())
        }
        val digest = sha.digest().joinToString("") { "%02x".format(it) }
        check(digest == "b2d046c5555848aadb06a35e621b44a18fe52d595a575e2207f21d329c82c151") {
            "The W2T launcher artwork differs from the approved brand"
        }
        val parser = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder()
        for (file in manifests) {
            val app = parser.parse(file).getElementsByTagName("application").item(0) as Element
            val nodes = app.getElementsByTagName("*")
            val ns = "http://schemas.android.com/apk/res/android"
            for (index in -1 until nodes.length) {
                val item = if (index == -1) app else nodes.item(index) as Element
                if (item.tagName !in setOf("application", "activity", "activity-alias", "intent-filter")) continue
                for (attr in listOf("icon", "roundIcon")) {
                    if ((item === app && file.parentFile.name == "main") || item.hasAttributeNS(ns, attr))
                        check(item.getAttributeNS(ns, attr) == "@mipmap/ic_w2t") {
                            "Unexpected launcher $attr in $file"
                        }
                }
            }
        }
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(verifyW2tReleaseIcon) }
