import java.util.Base64

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.jetbrains.kotlin.android)
}

android {
    namespace = "com.mobilerun.portal"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.zohaib.freepilotlive"
        minSdk = 26
        targetSdk = 34
        versionCode = (project.findProperty("versionCode") as String).toInt()
        versionName = project.findProperty("versionName") as String

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        setProperty("archivesBaseName", "$applicationId-$versionName")

        val updateFeedUrl =
            (project.findProperty("updateFeedUrl") as String?)
                ?: "https://github.com/droidrun/mobilerun-portal/releases/latest/download/latest.json"
        buildConfigField(
            "String",
            "UPDATE_FEED_URL",
            "\"${updateFeedUrl.replace("\\", "\\\\").replace("\"", "\\\"")}\"",
        )
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    androidResources {
        generateLocaleConfig = true
    }

    signingConfigs {
        // Pin the debug key to a persistent workspace keystore so successive
        // Gemini Live builds install over each other (the default debug
        // keystore location varies with the build environment HOME).
        getByName("debug") {
            val pinned = file("../../debug.keystore")
            if (pinned.exists()) {
                storeFile = pinned
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        create("release") {
            storeFile = file(System.getenv("DROIDRUN_KEYSTORE_PATH") ?: "/dev/null")
            storePassword = System.getenv("DROIDRUN_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("DROIDRUN_KEYSTORE_KEY_ALIAS")
            keyPassword = System.getenv("DROIDRUN_KEYSTORE_KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }
}

dependencies {

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.swiperefreshlayout)
    implementation(libs.java.websocket)
    implementation(libs.webrtc)
    implementation(libs.okhttp)
    implementation(libs.zxing.core)
    testImplementation(libs.junit)
    testImplementation(libs.json)
    testImplementation(libs.mockk)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}

// HD character art is stored as base64 text in art/ (so it can be pushed
// through text-only tooling) and decoded into real image resources at build.
val generatedArtRes = layout.buildDirectory.dir("generated/freepilotArtRes")
val decodeCharacterArt by tasks.registering {
    val artDir = file("art")
    inputs.dir(artDir)
    outputs.dir(generatedArtRes)
    doLast {
        val outDir = generatedArtRes.get().asFile.resolve("drawable-nodpi")
        outDir.mkdirs()
        artDir.listFiles { f -> f.name.endsWith(".b64.txt") }?.forEach { src ->
            val target = outDir.resolve(src.name.removeSuffix(".b64.txt"))
            target.writeBytes(Base64.getMimeDecoder().decode(src.readText()))
        }
    }
}
android.sourceSets.getByName("main") {
    res.srcDir(generatedArtRes)
}
tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("Resources") ||
        name.startsWith("process") && name.endsWith("Resources") ||
        name == "preBuild"
    ) {
        dependsOn(decodeCharacterArt)
    }
}
