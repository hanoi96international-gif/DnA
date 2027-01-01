// Eigener Build für die Windows-App: braucht kein Android-Plugin und stört den Fire-TV-Build nicht.
// Bauen: ./gradlew -p desktop run | test | packageMsi
// Googles Spiegel vor Maven Central: Das Original wies die Prüfrechner mit „429 Too Many Requests“ ab, und der ganze Lauf war rot.
pluginManagement {
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}

rootProject.name = "DnA-TV-Windows"
