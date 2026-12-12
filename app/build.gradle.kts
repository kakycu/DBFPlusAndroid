plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

import java.util.Properties

// Carga la configuracion de firma desde keystore.properties (no se sube a git).
val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties()
if (keystorePropertiesFile.exists()) {
    keystoreProperties.load(keystorePropertiesFile.inputStream())
}

android {
    namespace = "com.dbfplus.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.dbfplus.android"
        minSdk = 24
        targetSdk = 36
        versionCode = 10
        versionName = "1.0.10"
    }

    signingConfigs {
        create("release") {
            if (keystorePropertiesFile.exists()) {
                storeFile = file(keystoreProperties["storeFile"]!!.toString())
                storePassword = keystoreProperties["storePassword"]!!.toString()
                keyAlias = keystoreProperties["keyAlias"]!!.toString()
                keyPassword = keystoreProperties["keyPassword"]!!.toString()
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (keystorePropertiesFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = false
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    // Fijamos versiones que existen en la cache local para poder compilar sin
    // conexion a Google Maven. Si tienes Internet, puedes borrar este bloque.
    configurations.all {
        resolutionStrategy {
            force("androidx.activity:activity:1.9.2")
            force("androidx.activity:activity-ktx:1.9.2")
            force("androidx.core:core:1.13.1")
            force("androidx.core:core-ktx:1.13.1")
            force("androidx.lifecycle:lifecycle-runtime:2.6.2")
            force("androidx.lifecycle:lifecycle-viewmodel:2.6.2")
            force("androidx.lifecycle:lifecycle-viewmodel-ktx:2.6.2")
            force("androidx.fragment:fragment:1.5.4")
            force("androidx.savedstate:savedstate:1.2.1")
            force("androidx.emoji2:emoji2:1.3.0")
            force("androidx.constraintlayout:constraintlayout:2.1.4")
            force("androidx.recyclerview:recyclerview:1.1.0")
        }
    }
}

// Copia el APK de release con el nombre de distribucion DBFPlusUnicornio.apk
// en la carpeta dist/ del proyecto.
tasks.register<Copy>("distReleaseApk") {
    dependsOn("assembleRelease")
    from(layout.buildDirectory.file("outputs/apk/release/app-release.apk"))
    into(rootProject.layout.projectDirectory.dir("dist"))
    rename { "DBFPlusUnicornio.apk" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.1.0")
    implementation("androidx.documentfile:documentfile:1.0.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    // Cliente MySQL por JDBC, para conectar con el servidor de la red.
    // 5.1.49 no usa java.sql.DriverAction (Java 9+), que no existe en Android.
    implementation("mysql:mysql-connector-java:5.1.49")
}
