plugins {
    id("org.gradle.kotlin.kotlin-dsl") version "6.7.6"
}

repositories {
    gradlePluginPortal()
    mavenCentral()
}

dependencies {
    implementation(gradleApi())
    // JsonSlurper is retained only as a JSON parser for the Fabric/Modrinth APIs.
    implementation(localGroovy())
}
