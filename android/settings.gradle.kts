pluginManagement {
    repositories {
        maven { url = uri("../local-repo") }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven { url = uri("../local-repo") }
    }
}
rootProject.name = "Bifrost"
include(":app")
