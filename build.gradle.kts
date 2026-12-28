import com.vanniktech.maven.publish.DeploymentValidation
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    kotlin("jvm") version "2.5.0"
    `java-library`
    id("com.vanniktech.maven.publish") version "0.37.0"
    jacoco
}

group = property("group") as String
version = property("version") as String

repositories {
    mavenCentral()
}

dependencies {
    // These are `api` dependencies, so every Android consumer inherits them, and a release that dexes
    // can still fail at run time on an older Android. The README promises API 26+; the
    // android-emulator CI job runs the SDK there, so check it passes before merging an upgrade.
    api("com.fasterxml.jackson.core:jackson-databind:2.23.1")
    api("com.fasterxml.jackson.module:jackson-module-kotlin:2.23.1")

    compileOnly("com.google.android:android:4.1.1.4")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:6.1.3")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testImplementation("com.google.android:android:4.1.1.4")
}

kotlin {
    // Build with JDK 21, but emit Java 11 bytecode so the artifact runs on the JDK 11+ and
    // Android consumers the README promises. Without this, the class files target JDK 21.
    jvmToolchain(21)
    // The kotlin-stdlib version the published POM asks for. It would otherwise follow the Kotlin plugin
    // version, and an app's compiler can only read a stdlib up to one minor release newer than itself.
    // The compatibility/oldest-kotlin build in CI checks the result.
    coreLibrariesVersion = "2.2.21"
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
        // Emit Kotlin 2.2 metadata so consumers on Kotlin 2.2 and newer can read the artifact. Kotlin 2.5 can't compile below 2.2.
        apiVersion.set(KotlinVersion.KOTLIN_2_2)
        languageVersion.set(KotlinVersion.KOTLIN_2_2)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions.freeCompilerArgs.add("-Xjsr305=strict")
}

// JUnit 6 needs Java 17, so the tests are compiled for 17. The shipped (main) code still targets 11.
tasks.named<KotlinCompile>("compileTestKotlin") {
    compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
}
tasks.named<JavaCompile>("compileTestJava") {
    sourceCompatibility = JavaVersion.VERSION_17.toString()
    targetCompatibility = JavaVersion.VERSION_17.toString()
}

tasks.test {
    useJUnitPlatform()
    finalizedBy(tasks.jacocoTestReport)
}

jacoco {
    toolVersion = "0.8.12"
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    classDirectories.setFrom(
        files(
            classDirectories.files.map {
                fileTree(it) {
                    exclude(
                        "com/zenmanage/kotlin/errors/**",
                        "com/zenmanage/kotlin/api/**",
                        "com/zenmanage/kotlin/flags/FlagData*",
                        "com/zenmanage/kotlin/flags/RulesResponse*",
                        "com/zenmanage/kotlin/flags/Rule.class",
                        "com/zenmanage/kotlin/flags/RuleCondition*",
                        "com/zenmanage/kotlin/flags/RuleValue*",
                        "com/zenmanage/kotlin/flags/RawFlagValue*",
                        "com/zenmanage/kotlin/flags/TargetValue*",
                        "com/zenmanage/kotlin/flags/FlagTarget*",
                        "com/zenmanage/kotlin/flags/RolloutData*",
                        "com/zenmanage/kotlin/flags/FlagType*"
                    )
                }
            }
        )
    )
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
}

tasks.jacocoTestCoverageVerification {
    classDirectories.setFrom(tasks.jacocoTestReport.get().classDirectories)
    violationRules {
        rule {
            limit {
                counter = "LINE"
                value = "COVEREDRATIO"
                minimum = "0.65".toBigDecimal()
            }
            limit {
                counter = "BRANCH"
                value = "COVEREDRATIO"
                minimum = "0.34".toBigDecimal()
            }
        }
    }
}

tasks.check {
    dependsOn(tasks.jacocoTestCoverageVerification)
}

// Maven Central (Central Portal). The plugin builds the sources and Javadoc jars, and reads the POM
// name, license, developer and SCM fields from the POM_* keys in gradle.properties. It signs the
// publication when a signing key is configured. Credentials and key material come from Gradle
// properties or ORG_GRADLE_PROJECT_* environment variables.
mavenPublishing {
    // `publishToMavenCentral` releases the upload without a manual step in the Central Portal, then
    // waits until the Portal reports it as published, so the release workflow fails if it is not.
    // SONATYPE_CLOSE_TIMEOUT_SECONDS in gradle.properties sets how long it waits.
    publishToMavenCentral(automaticRelease = true, validateDeployment = DeploymentValidation.PUBLISHED)

    if (hasProperty("signingInMemoryKey") || hasProperty("signing.keyId")) {
        signAllPublications()
    }

    coordinates(group.toString(), "zenmanage-kotlin", version.toString())
}

publishing {
    // Secondary channel: GitHub Packages. Consumers need a token with read:packages to resolve it.
    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/zenmanage/zenmanage-kotlin")
            credentials {
                username = System.getenv("GITHUB_ACTOR")
                password = System.getenv("GITHUB_TOKEN")
            }
        }
    }
}
