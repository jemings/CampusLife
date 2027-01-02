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
val backup = contractPackage.dir("backup")

// Contract.kt reads the schemas themselves, so what the Hub's validator refuses is refused here.
tasks.processResources {
    from(contractSchemas) { into("campuslife/contract/schemas") }
    from(backup.dir("schemas")) { into("campuslife/contract/schemas") }
}

// Written by services/agent/tests/owner_cases.py, which has the Hub answer them, and by packages/api-contracts/tests/backup_cases.py,
// which has the reference. The comparisons run only then, and nothing else does.
val comparisons = listOf(
    Triple("CAMPUSLIFE_OWNER_CASES", "campuslife.owner.cases", "campuslife.owner.OwnerComparisonTest"),
    Triple("CAMPUSLIFE_BACKUP_CASES", "campuslife.backup.cases", "campuslife.owner.BackupComparisonTest"),
).map { (variable, property, test) -> Triple(providers.environmentVariable(variable), property, test) }

tasks.test {
    testLogging.events(TestLogEvent.FAILED, TestLogEvent.STANDARD_OUT)
    inputs.dir(contractFixtures).withPropertyName("contractFixtures").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(ownerVectors).withPropertyName("ownerVectors").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(backup).withPropertyName("backup").withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("campuslife.contract.fixtures", contractFixtures.asFile.canonicalPath)
    systemProperty("campuslife.owner.vectors", ownerVectors.asFile.canonicalPath)
    systemProperty("campuslife.backup.fixtures", backup.dir("fixtures").asFile.canonicalPath)
    val compares = comparisons.any { (cases) -> cases.isPresent }
    for ((cases, property, test) in comparisons) {
        if (cases.isPresent) {
            inputs.dir(cases.get()).withPropertyName(property).withPathSensitivity(PathSensitivity.RELATIVE)
            systemProperty(property, cases.get())
            filter.includeTestsMatching(test)
        } else if (!compares) {
            filter.excludeTestsMatching(test)
        }
    }
}
