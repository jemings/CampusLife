import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `java-library`
    `java-test-fixtures`
    alias(libs.plugins.kotlin.jvm)
}

// The app runs this module as it runs :wire, so it keeps to the same class library.
val jdkRelease: String = libs.versions.wireJdkRelease.get()

java {
    sourceCompatibility = JavaVersion.toVersion(jdkRelease)
    targetCompatibility = JavaVersion.toVersion(jdkRelease)
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.fromTarget(jdkRelease)
        freeCompilerArgs.add("-Xjdk-release=$jdkRelease")
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release = JavaVersion.toVersion(jdkRelease).majorVersion.toInt()
}

dependencies {
    implementation(project(":wire"))
    testFixturesImplementation(project(":wire"))
    testImplementation(libs.junit)
}

val contractPackage = layout.projectDirectory.dir("../../../packages/api-contracts")
val contractSchemas = contractPackage.dir("schemas")
val contractFixtures = contractPackage.dir("fixtures")
val ownerVectors = contractPackage.dir("owner/vectors")

// Contract.kt reads the schemas themselves, so what the Hub's validator refuses is refused here.
tasks.processResources {
    from(contractSchemas) { into("campuslife/contract/schemas") }
}

// Written by services/agent/tests/owner_cases.py, which has the Hub answer them; OwnerComparisonTest runs only then.
val ownerCases = providers.environmentVariable("CAMPUSLIFE_OWNER_CASES")

tasks.test {
    testLogging.events(TestLogEvent.FAILED, TestLogEvent.STANDARD_OUT)
    inputs.dir(contractFixtures).withPropertyName("contractFixtures").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(ownerVectors).withPropertyName("ownerVectors").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("campuslife.contract.fixtures", contractFixtures.asFile.canonicalPath)
    systemProperty("campuslife.owner.vectors", ownerVectors.asFile.canonicalPath)
    if (ownerCases.isPresent) {
        inputs.dir(ownerCases.get()).withPropertyName("ownerCases").withPathSensitivity(PathSensitivity.RELATIVE)
        systemProperty("campuslife.owner.cases", ownerCases.get())
        filter.includeTestsMatching("campuslife.owner.OwnerComparisonTest")
    } else {
        filter.excludeTestsMatching("campuslife.owner.OwnerComparisonTest")
    }
}
