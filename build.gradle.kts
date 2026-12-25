plugins {
    id("com.android.application") version "9.4.1" apply false
    id("com.android.library") version "9.4.1" apply false
}

group = "com.weenas"
version = providers.gradleProperty("miconnectVersion").orNull
    ?: providers.environmentVariable("GITHUB_REF_NAME").orNull
        ?.removePrefix("v")
    ?: "0.1.0-SNAPSHOT"
