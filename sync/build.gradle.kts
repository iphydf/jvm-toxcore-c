plugins {
    kotlin("jvm") version "2.3.21"
    `java-library`
    // Shares the conformance cases and the JSON reader with the clients' tests.
    `java-test-fixtures`
    `maven-publish`
}

group = "org.toktok"
version = "0.0.1"

repositories {
    mavenCentral()
}

testing.suites.named<JvmTestSuite>("test") {
    useKotlinTest("2.3.21")
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            artifactId = "toxsync"
            from(components["java"])
        }
    }
}
