import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application") version "8.9.2"
    id("org.jetbrains.kotlin.android") version "2.1.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.21"
}

fun configString(name: String): String =
    "\"" + providers.environmentVariable(name).orNull.orEmpty()
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r") + "\""

val contractVersion = providers.exec {
    workingDir(rootProject.file(".."))
    commandLine("node", "scripts/native-contract.mjs")
}.standardOutput.asText.map { it.trim() }

val sharedDir = layout.buildDirectory.dir("sharedAssets")
val sharedAssets = tasks.register<Sync>("sharedAssets") {
    val swift = rootProject.file("../macos/Sources")
    from(swift.resolve("NutriCore/Resources")) { include("Contracts.json") }
    from(swift.resolve("NutriApp/Resources/Fonts"))
    from(swift.resolve("NutriApp/Resources/Icons")) { include("LUCIDE-LICENSE.txt") }
    from(swift.resolve("NutriApp")) {
        include("NativeTranslations.swift")
        rename { "NativeTranslations.txt" }
        filter { line: String -> if (line.trim().startsWith("\"")) line else null }
    }
    inputs.property("contractVersion", contractVersion)
    into(sharedDir)
    doLast {
        destinationDir.resolve("native-contract.txt").writeText(contractVersion.get())
        listOf("Contracts.json", "NativeTranslations.txt", "SpaceGrotesk.ttf", "Inter.ttf", "JetBrainsMono.ttf").forEach {
            check(destinationDir.resolve(it).length() > 0) { "Missing Android asset $it" }
        }
    }
}

android {
    sourceSets["main"].assets.srcDir(sharedDir)
    sourceSets["test"].resources.srcDir(rootProject.file("../macos/Sources/NutriCore/Resources"))
    namespace = "app.nutrimetry.android"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "app.nutrimetry.android"
        minSdk = 26
        targetSdk = 35
        versionCode = providers.environmentVariable("GITHUB_RUN_NUMBER").orNull?.toInt() ?: 1
        versionName = "1.1.0"

        buildConfigField("String", "SUPABASE_URL", configString("SUPABASE_URL"))
        buildConfigField("String", "SUPABASE_ANON_KEY", configString("ANON_KEY"))
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

tasks.named("preBuild") { dependsOn(sharedAssets) }

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

dependencies {
    val compose = platform("androidx.compose:compose-bom:2025.05.01")
    implementation(compose)
    androidTestImplementation(compose)

    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
