import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val ksFile: File = rootProject.file("keystore.properties")
val ks = Properties().also { p -> if (ksFile.exists()) ksFile.inputStream().use { p.load(it) } }

android {
    namespace = "com.ldmirror.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ldmirror.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 35
        versionName = "3.0.1"
    }

    // Assinatura: lida do arquivo local keystore.properties (NÃO vai para o GitHub).
    // Sem ele, o release é assinado com a chave de depuração padrão (serve para testar).
    signingConfigs {
        if (ksFile.exists()) create("release") {
            storeFile = rootProject.file(ks.getProperty("storeFile"))
            storePassword = ks.getProperty("storePassword")
            keyAlias = ks.getProperty("keyAlias")
            keyPassword = ks.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { abortOnError = false }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

tasks.withType<Test> {
    environment("SPS_TEST_DIR", System.getenv("SPS_TEST_DIR") ?: "")
    testLogging { showStandardStreams = true }
}
