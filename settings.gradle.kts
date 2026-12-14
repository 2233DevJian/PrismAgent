pluginManagement {
    repositories {
        val mirror = System.getenv("PRISM_GOOGLE_MAVEN")
        if (mirror.isNullOrBlank()) google() else maven(mirror)
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        val mirror = System.getenv("PRISM_GOOGLE_MAVEN")
        if (mirror.isNullOrBlank()) google() else maven(mirror)
    }
}
rootProject.name = "Prism"
include(":app")
