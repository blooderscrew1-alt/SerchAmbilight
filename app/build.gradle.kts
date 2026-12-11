plugins {
    id("com.android.application")
}

// Nombre usado tanto en el manifest como en el archivo APK generado, para
// identificar siempre la versión instalable sin abrirla.
val appVersionName = "1.1.10"
val appApkName = "SerchAmbilight-v$appVersionName.apk"

android {
    namespace = "com.serch.ambilight"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.serch.ambilight"
        minSdk = 23
        targetSdk = 36
        versionCode = 14
        versionName = appVersionName
    }

    signingConfigs {
        create("debugConfig") {
            storeFile = file("${rootDir}/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debugConfig")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

// Copia el APK compilado con el nombre versionado, junto al build y en apk/.
// Así el archivo instalable siempre se identifica por su versión.
tasks.register("versionedApk") {
    group = "distribution"
    description = "Copia el APK de depuración con nombre y versión a build/ y apk/."
    doLast {
        val src = layout.buildDirectory.file("outputs/apk/debug/app-debug.apk").get().asFile
        if (!src.exists()) return@doLast
        val destinations = listOf(
            src.parentFile,
            rootProject.layout.projectDirectory.dir("apk").asFile
        )
        destinations.forEach { dir ->
            dir.mkdirs()
            // Deja sólo el APK de la versión actual; las anteriores ya están
            // publicadas en GitHub y así la carpeta no se llena de archivos.
            dir.listFiles()
                ?.filter {
                    it.isFile &&
                        it.name.startsWith("SerchAmbilight-v") &&
                        it.name.endsWith(".apk") &&
                        it.name != appApkName
                }
                ?.forEach { it.delete() }
            src.copyTo(File(dir, appApkName), overwrite = true)
        }
    }
}

// Cualquier assembleDebug (incluido el de Android Studio) deja la copia versionada.
tasks.configureEach {
    if (name == "assembleDebug") finalizedBy("versionedApk")
}

// Alias para compilar y exportar en un solo paso.
tasks.register("exportApk") {
    group = "distribution"
    description = "Compila el APK y lo exporta con nombre versionado."
    dependsOn("assembleDebug")
}

dependencies {
    implementation("com.google.zxing:core:3.5.3")
}
