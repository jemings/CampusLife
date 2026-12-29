import org.gradle.api.tasks.testing.logging.TestLogEvent

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

// The one version of the Hub and of this app (#286 decision 12). services/agent/hatch_version.py refuses the same.
val versionFile = rootProject.layout.projectDirectory.file("../../VERSION")
val versionPath: String = versionFile.asFile.canonicalPath
val versionText: String = providers.fileContents(versionFile).asText.orNull
    ?: throw GradleException("$versionPath is missing: it holds the version of the Hub and of the Android app")
val appVersionCode: Long = Regex("""(0|[1-9][0-9]{0,3})\.(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})(?:\r?\n)?""")
    .matchEntire(versionText)?.destructured
    ?.let { (major, minor, patch) -> major.toLong() * 1_000_000 + minor.toLong() * 1_000 + patch.toLong() }
    ?: 0
if (appVersionCode !in 1L..2_100_000_000L) {
    throw GradleException(
        "$versionPath holds \"${versionText.take(40).replace("\r", "\\r").replace("\n", "\\n")}\", which is no version: " +
            "it must be one line M.m.p of plain numbers, with m and p at most 999, from 0.0.1 to 2100.0.0",
    )
}

android {
    namespace = "campuslife.android"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "campuslife.android"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = appVersionCode.toInt()
        versionName = versionText.trimEnd()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.toVersion(libs.versions.jvmTarget.get())
        targetCompatibility = JavaVersion.toVersion(libs.versions.jvmTarget.get())
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

val roomSchemas = layout.projectDirectory.dir("schemas")

ksp {
    arg("room.schemaLocation", roomSchemas.asFile.path)
}

val referenceDdl = layout.projectDirectory.file("../../../packages/api-contracts/ddl/client.sql")
val contractFixtures = layout.projectDirectory.dir("../../../packages/api-contracts/fixtures")
val contractSchemas = layout.projectDirectory.dir("../../../packages/api-contracts/schemas")

// Set by services/agent/e2e/hub_session.py around a Hub it serves (decision 4); the tests under e2e run only then.
val e2eHubUrl = providers.environmentVariable("CAMPUSLIFE_E2E_URL")
val e2eOffer = providers.environmentVariable("CAMPUSLIFE_E2E_OFFER")

tasks.withType<Test>().configureEach {
    testLogging.events(TestLogEvent.FAILED, TestLogEvent.STANDARD_OUT)
    inputs.file(referenceDdl)
        .withPropertyName("referenceDdl")
        .withPathSensitivity(PathSensitivity.NONE)
    inputs.dir(contractFixtures)
        .withPropertyName("contractFixtures")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("campuslife.contract.ddl", referenceDdl.asFile.canonicalPath)
    systemProperty("campuslife.contract.fixtures", contractFixtures.asFile.canonicalPath)
    inputs.dir(contractSchemas)
        .withPropertyName("contractSchemas")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("campuslife.contract.schemas", contractSchemas.asFile.canonicalPath)
    inputs.dir(roomSchemas)
        .withPropertyName("roomSchemas")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("campuslife.room.schemas", roomSchemas.asFile.canonicalPath)
    if (e2eHubUrl.isPresent) {
        systemProperty("campuslife.e2e.url", e2eHubUrl.get())
        systemProperty("campuslife.e2e.offer", e2eOffer.get())
        filter.includeTestsMatching("campuslife.android.e2e.*")
    } else {
        filter.excludeTestsMatching("campuslife.android.e2e.*")
    }
}

dependencies {
    implementation(project(":wire"))
    implementation(libs.kotlinx.coroutines.core)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.material3.adaptive)
    implementation(libs.compose.material3.adaptive.navigation.suite)
    implementation(libs.activity.compose)
    implementation(libs.room.runtime)
    ksp(libs.room.compiler)
    implementation(libs.work.runtime)
    implementation(libs.okhttp)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.compose)
    implementation(libs.zxing.core)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.ext.junit)
    testImplementation(libs.work.testing)
    testImplementation(libs.window.testing)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}
