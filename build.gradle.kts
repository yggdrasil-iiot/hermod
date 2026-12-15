plugins {
    kotlin("jvm") version "2.2.0" apply false
    kotlin("plugin.spring") version "2.2.0" apply false
}
allprojects {
    repositories { mavenCentral() }
    // Docker Engine 29 accepts API 1.44 and newer; Testcontainers 1.20 sends an older default
    // and cannot find Docker. Pin the API version for every test JVM.
    tasks.withType<Test>().configureEach { systemProperty("api.version", "1.44") }
}
