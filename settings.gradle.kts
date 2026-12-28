pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "Mobilerun"
include(":app")
if (providers.gradleProperty("includeTestApps").orNull == "true") {
    include(":testapps:fake-youtube")
    include(":testapps:fake-brave")
    include(":testapps:fake-chrome")
    include(":testapps:fake-instagram")
    include(":testapps:fake-apps")
}