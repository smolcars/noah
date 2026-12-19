plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.noahwallet.appfunctions"
    compileSdk = 37

    defaultConfig {
        minSdk = 24
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Match :app's strict Android Lint policy so library findings cannot escape CI.
    lint {
        checkAllWarnings = true
        warningsAsErrors = true
        abortOnError = true
        disable += setOf(
            "ThreadConstraint",
            "WrongThreadInterprocedural",
            "NewerVersionAvailable",
            "GradleDependency",
            "AndroidGradlePluginVersion",
        )
    }
}

kotlin {
    compilerOptions { allWarningsAsErrors.set(true) }
}

dependencies {
    api(libs.appfunctions)
    implementation(libs.kotlinx.coroutines.android)
    ksp(libs.appfunctions.compiler)
    constraints {
        // Align with the version already verified in gradle/verification-metadata.xml (used by :app).
        implementation(libs.concurrent.futures)
    }
}
