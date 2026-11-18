import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Release signing (see BUILDING.md): environment variables first, then local.properties.
// Nothing set: the release APK is built unsigned. Keystores are never committed (.gitignore).
val localProperties = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}

fun signingValue(env: String, property: String): String? =
    (providers.environmentVariable(env).orNull ?: localProperties.getProperty(property))?.trim()?.takeIf { it.isNotEmpty() }

val releaseSigning: Map<String, String?> = mapOf(
    "Q2I_KEYSTORE" to signingValue("Q2I_KEYSTORE", "q2i.keystore"),
    "Q2I_KEYSTORE_PASSWORD" to signingValue("Q2I_KEYSTORE_PASSWORD", "q2i.keystore.password"),
    "Q2I_KEY_ALIAS" to signingValue("Q2I_KEY_ALIAS", "q2i.key.alias"),
    "Q2I_KEY_PASSWORD" to signingValue("Q2I_KEY_PASSWORD", "q2i.key.password"),
)
val releaseKeystore: File? = releaseSigning["Q2I_KEYSTORE"]?.let { rootProject.file(it) }
if (releaseKeystore != null) {
    val missing = releaseSigning.filterValues { it == null }.keys
    if (missing.isNotEmpty()) throw GradleException("Release signing: Q2I_KEYSTORE is set, but ${missing.joinToString()} ${if (missing.size == 1) "is" else "are"} not (see BUILDING.md).")
    if (!releaseKeystore.isFile) throw GradleException("Release signing: keystore not found: $releaseKeystore")
}

android {
    namespace = "dev.q2i"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.q2i"
        minSdk = 32
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
        // Quest 2 is arm64 only; keeps the native TLS/crypto libraries small.
        ndk { abiFilters += "arm64-v8a" }
    }

    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = releaseSigning["Q2I_KEYSTORE_PASSWORD"]
                keyAlias = releaseSigning["Q2I_KEY_ALIAS"]
                keyPassword = releaseSigning["Q2I_KEY_PASSWORD"]
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("release")
            // R8 + resource shrinking: the debug APK is ~40 MB, mostly unused BouncyCastle and Compose code.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/versions/9/OSGI-INF/MANIFEST.MF", "org/bouncycastle/pqc/**",
            // CertPathReviewer messages (unused; duplicated in bcprov and bcpkix).
            "org/bouncycastle/x509/CertPathReviewerMessages*.properties", "org/bouncycastle/pkix/CertPathReviewerMessages*.properties",
        )
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.libadb)
    implementation(libs.conscrypt)
    implementation(libs.bouncycastle.pkix)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit)
}

// Bundles every catalog JSON file from the repo root as assets/catalog/.
abstract class CopyCatalog : DefaultTask() {
    @get:InputFiles
    abstract val sources: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val out = outputDir.get().asFile.resolve("catalog")
        out.deleteRecursively()
        out.mkdirs()
        sources.files.filter { it.isFile }.forEach { it.copyTo(out.resolve(it.name)) }
    }
}

val copyCatalog = tasks.register<CopyCatalog>("copyCatalog") {
    sources.from(rootProject.fileTree("catalog") { include("*.json") })
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(copyCatalog, CopyCatalog::outputDir)
    }
}
