plugins {
    id("com.android.application") version "8.5.2"
    id("org.jetbrains.kotlin.android") version "1.9.25"
}

android {
    kotlinOptions { jvmTarget = "1.8" }
    namespace = "com.neostream.ex5lab"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    defaultConfig { minSdk = 26; targetSdk = 30 }
}
val renderer by tasks.registering(Sync::class) {
    from("../../app/src/main/java/com/neostream/app") {
        include("engine/FrameSlots.kt","engine/GpuPresenter.kt","engine/VideoZoomTransform.kt","model/PlayerConfig.kt")
    }
    into(layout.buildDirectory.dir("renderer"))
}
android.sourceSets["main"].java.srcDir(renderer)
tasks.named("preBuild") { dependsOn(renderer) }
