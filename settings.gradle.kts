pluginManagement {
    repositories {
        // Espejo local opcional: permite compilar sin Internet si ya existen
        // los artefactos en la cache de Gradle.
        val localM2 = File(System.getProperty("user.home"), ".gradle/local-m2")
        if (localM2.exists()) {
            maven { url = uri(localM2) }
        }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        val localM2 = File(System.getProperty("user.home"), ".gradle/local-m2")
        if (localM2.exists()) {
            maven { url = uri(localM2) }
        }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        google()
        mavenCentral()
    }
}

rootProject.name = "DBFPlusAndroid"
include(":app")
