import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "net.bitplane.android.resample"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "net.bitplane.android.resample"
        minSdk = 26
        targetSdk = 37
        // CI passes these from the release tag (see .github/workflows/release.yml).
        versionCode = providers.gradleProperty("versionCode").orNull?.toInt() ?: 1
        versionName = providers.gradleProperty("versionName").orNull ?: "0.1-dev"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Release signing comes from the environment so the keystore never lives in the repo.
    val keystorePath = providers.environmentVariable("SIGNING_KEYSTORE_PATH").orNull
    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = providers.environmentVariable("SIGNING_KEYSTORE_PASSWORD").get()
                keyAlias = providers.environmentVariable("SIGNING_KEY_ALIAS").get()
                keyPassword = providers.environmentVariable("SIGNING_KEY_PASSWORD").get()
            }
        }
    }

    buildTypes {
        // Like release, but signed with the debug key: for measuring speed, which a debuggable
        // build can't show.
        create("profile") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    // Lists the app's languages for Android 13+'s per-app language setting.
    androidResources { generateLocaleConfig = true }

    // Every language in every install: search falls back to English, and the per-app language
    // setting can switch without a download. The strings are a few kilobytes.
    bundle { language { enableSplit = false } }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_21 } }
}

val generateTranslations = tasks.register<GenerateTranslations>("generateTranslations") {
    translations.set(rootProject.layout.projectDirectory.dir("translations"))
    english.set(layout.projectDirectory.file("src/main/res/values/strings.xml"))
    script.set(rootProject.layout.projectDirectory.file("tools/translations.py"))
    output.set(layout.buildDirectory.dir("generated/translations/res"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.res?.addGeneratedSourceDirectory(generateTranslations, GenerateTranslations::output)
    }
}

dependencies {
    implementation(libs.core.ktx)
    implementation(libs.activity.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.ui)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
}

// -Ppromo runs the promo soundtrack renderer (src/test/.../promo/Soundtrack.kt), skipped otherwise.
tasks.withType<Test>().configureEach {
    providers.gradleProperty("promo").orNull?.let { systemProperty("promo", it) }
}
