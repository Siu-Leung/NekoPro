repositories {
    google()
    mavenCentral()
    gradlePluginPortal()
    maven(url = "https://jitpack.io") {
        content {
            includeModule("com.github.jenly1314", "zxing-lite")
            includeModule("com.github.daniel-stoneuk", "material-about-library")
        }
    }
}