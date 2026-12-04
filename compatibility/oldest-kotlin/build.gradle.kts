// An app on the oldest Kotlin the README promises, using the SDK the way a user gets it: from the
// published POM. It fails to compile when the SDK, or one of its dependencies, ships Kotlin metadata
// that this compiler can't read.
//
// Run from the repository root:
//   ./gradlew publishToMavenLocal
//   ./gradlew -p compatibility/oldest-kotlin clean run
import java.util.Properties

plugins {
    // Matches "Kotlin 2.0+" in the README. Raise both together.
    kotlin("jvm") version "2.0.0"
    application
}

val sdkVersion: String = Properties()
    .apply { file("../../gradle.properties").inputStream().use { load(it) } }
    .getProperty("version")

repositories {
    // Only the local build of the SDK, never a release of the same version from Maven Central.
    exclusiveContent {
        forRepository { mavenLocal() }
        filter { includeModule("com.zenmanage", "zenmanage-kotlin") }
    }
    mavenCentral()
}

dependencies {
    implementation("com.zenmanage:zenmanage-kotlin:$sdkVersion")
}

application {
    mainClass.set("OldestKotlinAppKt")
}
