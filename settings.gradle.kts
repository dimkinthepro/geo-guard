plugins {
    // Автоматически скачивает JDK для jvmToolchain(21), если он не установлен
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "geo-guard"
