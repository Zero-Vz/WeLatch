plugins { id("com.android.library") }

android {
    namespace = "com.silentguard.welatch"
    compileSdk = 35

    defaultConfig { minSdk = 27 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets {
        getByName("main") {
            java.setSrcDirs(listOf("java"))
            assets.setSrcDirs(listOf("assets"))
        }
    }
}

dependencies {
    // No hook-framework dependency: the ART hook backend is LSPlant in the native loader,
    // and the Java-side bridge (HookBridge) is provided inside this DEX.
}
