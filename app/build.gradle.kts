plugins {
    id("com.android.application")
}

android {
    namespace = "cn.pylin.xmxczq"
    compileSdk = 36

    defaultConfig {
        applicationId = "cn.pylin.xmxczq"
        minSdk = 36
        targetSdk = 36
        versionCode = 26121801
        versionName = "v0.1.0"
    }

    signingConfigs {
        create("release") {
            val path = providers.gradleProperty("signStoreFile").orNull
                ?: System.getenv("SIGN_STORE_FILE")
            val pass = providers.gradleProperty("signStorePass").orNull
                ?: System.getenv("SIGN_STORE_PASS")
            val alias = providers.gradleProperty("signKeyAlias").orNull
                ?: System.getenv("SIGN_KEY_ALIAS")
            val keyPass = providers.gradleProperty("signKeyPass").orNull
                ?: System.getenv("SIGN_KEY_PASS")
                ?: pass

            if (path != null && pass != null && alias != null) {
                storeFile = file(path)
                storePassword = pass
                keyAlias = alias
                keyPassword = keyPass
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            vcsInfo {
                include = false
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            val rel = signingConfigs.getByName("release")
            if (rel.storeFile != null) {
                signingConfig = rel
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/*.version",
                "META-INF/services/**",
                "kotlin/**",
                "DebugProbesKt.bin"
            )
        }
    }
}

dependencies {
    compileOnly("io.github.libxposed:api:102.0.0")
}
