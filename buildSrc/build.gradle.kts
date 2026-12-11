plugins {
    id("kotlin-dsl")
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
