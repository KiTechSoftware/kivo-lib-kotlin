plugins {
    kotlin("jvm") version "2.5.0"
    `java-library`
    `maven-publish`
    signing
}

group = "com.kitechsoftware"
version = "0.1.0"

repositories { mavenCentral() }

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("com.google.re2j:re2j:1.9")
    implementation("com.networknt:json-schema-validator:3.0.9")
    testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin { jvmToolchain(21) }
tasks.test { useJUnitPlatform() }

java { withSourcesJar(); withJavadocJar() }





publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
            artifactId = "kivo-kotlin"
            pom {
                developers {
                    developer {
                        id.set("kitechsoftware")
                        name.set("KiTech Software")
                        url.set("https://github.com/KiTechSoftware")
                    }
                }
                scm {
                    url.set("https://github.com/KiTechSoftware/kivo-lib-kotlin")
                    connection.set("scm:git:https://github.com/KiTechSoftware/kivo-lib-kotlin.git")
                }
                name.set("Kivo for Kotlin")
                description.set("Kotlin/JVM implementation of Kivo 1.0")
                url.set("https://github.com/KiTechSoftware/kivo-lib-kotlin")
                licenses {
                    license {
                        name.set("Apache License, Version 2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0")
                    }
                }
            }
        }
    }
}

publishing {
    repositories {
        maven {
            name = "staging"
            url = uri(layout.buildDirectory.dir("staging-repo"))
        }
    }
}

if (System.getenv("SIGNING_KEY") != null) {
    signing {
        useInMemoryPgpKeys(System.getenv("SIGNING_KEY"), System.getenv("SIGNING_PASSWORD"))
        sign(publishing.publications["mavenJava"])
    }
}

tasks.named<Jar>("javadocJar") { from("README.md") }

tasks.jar { from("LICENSE") { into("META-INF") } }
