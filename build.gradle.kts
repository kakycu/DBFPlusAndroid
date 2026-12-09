buildscript {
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
    dependencies {
        classpath("com.android.tools.build:gradle:9.5.2")
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.2.10")
    }
}

// Los plugins se aplican en app/build.gradle.kts
