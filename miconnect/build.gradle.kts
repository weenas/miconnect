import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    id("maven-publish")
    id("signing")
}

android {
    namespace = "com.weenas.miconnect"
    compileSdk = 35

    defaultConfig {
        minSdk = 23
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
            withJavadocJar()
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = "com.weenas"
            artifactId = "miconnect"
            version = rootProject.version.toString()
            afterEvaluate {
                from(components["release"])
            }
            pom {
                name.set("miconnect")
                description.set(
                    "Clean-room Kotlin receiver compatible with Xiaomi MiPlay music casting",
                )
                url.set("https://github.com/weenas/miconnect")
                licenses {
                    license {
                        name.set("MIT License")
                        url.set("https://opensource.org/licenses/MIT")
                    }
                }
                developers {
                    developer {
                        id.set("weenas")
                        name.set("映湾科技 (Weenas)")
                    }
                }
                scm {
                    connection.set("scm:git:git://github.com/weenas/miconnect.git")
                    developerConnection.set("scm:git:ssh://github.com/weenas/miconnect.git")
                    url.set("https://github.com/weenas/miconnect")
                }
            }
        }
    }
    repositories {
        maven {
            name = "centralPortal"
            url = uri(
                "https://ossrh-staging-api.central.sonatype.com/" +
                    "service/local/staging/deploy/maven2/",
            )
            credentials {
                username = providers.environmentVariable("SONATYPE_USERNAME").orNull
                password = providers.environmentVariable("SONATYPE_PASSWORD").orNull
            }
        }
    }
}

signing {
    val signingKey = providers.environmentVariable("SIGNING_KEY").orNull
    val signingPassword = providers.environmentVariable("SIGNING_PASSWORD").orNull
    if (signingKey != null) {
        useInMemoryPgpKeys(signingKey, signingPassword)
        sign(publishing.publications["release"])
    }
}
