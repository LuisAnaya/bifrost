// Two build worlds:
// - The agent's VM builds fully offline against ../local-repo (a
//   Maven-layout repository seeded by hand; the VM's egress proxy
//   breaks normal repository access from Gradle).
// - Everywhere else (CI runners) resolves from the public repos.
// The local repo wins whenever it exists, so VM builds are unchanged.
// (The existence check is inlined: pluginManagement is evaluated
// separately and cannot see script-level values.)
pluginManagement {
    repositories {
        if (file("../local-repo").exists()) {
            maven { url = uri("../local-repo") }
        } else {
            gradlePluginPortal()
            google()
            mavenCentral()
        }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (file("../local-repo").exists()) {
            maven { url = uri("../local-repo") }
        } else {
            google()
            mavenCentral()
            maven { url = uri("https://jitpack.io") }
        }
    }
}
rootProject.name = "Bifrost"
include(":app")
