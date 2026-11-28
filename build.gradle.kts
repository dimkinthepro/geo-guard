import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.1.20"
    // Если доступна более новая версия 2.x — можно обновить
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "dev.geoguard"
version = "1.0.4"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        // Плагин зависит только от общей платформы, поэтому работает в любой IDE JetBrains.
        // Для запуска runIde в конкретной IDE можно заменить строку на:
        //   phpstorm("2024.2.5")   или   rustRover("2024.2.5")
        intellijIdeaCommunity("2024.2.5")
        bundledPlugin("org.jetbrains.plugins.terminal")
    }
}

intellijPlatform {
    buildSearchableOptions = false
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "242"          // 2024.2+
            untilBuild = provider { null }
        }
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        // совместимость с Kotlin stdlib, встроенной в IDE 2024.2
        apiVersion.set(KotlinVersion.KOTLIN_1_9)
    }
}
