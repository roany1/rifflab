pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // mirror di Maven Central (Google Cloud) se repo.maven.apache.org risponde male
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        maven("https://jitpack.io")   // NewPipeExtractor (solo app standalone)
    }
}
rootProject.name = "RiffLab"
include(":app", ":core")
