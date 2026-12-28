// Per-module configuration lives in each subproject. This file holds what the
// published modules share: coordinates, POM details and the bundle repository.

allprojects {
    group = "com.authio"
    version = "0.1.0"
}

subprojects {
    plugins.withId("maven-publish") {
        configure<PublishingExtension> {
            // `./gradlew publish` only writes here. Signing and the upload to
            // Maven Central happen in a separate CI job, so the build never
            // sees the keys (see README, Publishing).
            repositories.maven {
                name = "bundle"
                url = uri(rootProject.layout.buildDirectory.dir("central"))
            }
            publications.withType<MavenPublication>().configureEach {
                pom {
                    name.set(artifactId)
                    url.set("https://github.com/Authio-com/authio_kotlin")
                    licenses {
                        license {
                            name.set("MIT")
                            url.set("https://opensource.org/licenses/MIT")
                        }
                    }
                    developers {
                        developer {
                            id.set("authio")
                            name.set("Authio")
                            email.set("releases@authio.com")
                        }
                    }
                    scm {
                        connection.set("scm:git:https://github.com/Authio-com/authio_kotlin.git")
                        developerConnection.set("scm:git:ssh://git@github.com/Authio-com/authio_kotlin.git")
                        url.set("https://github.com/Authio-com/authio_kotlin")
                    }
                }
            }
        }
    }
}

tasks.register<Delete>("cleanAll") {
    delete(rootProject.layout.buildDirectory)
    subprojects.forEach { delete(it.layout.buildDirectory) }
}
