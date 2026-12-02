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
    }
}

rootProject.name = "VT"
include(":app")
include(":container")
include(":xposed")
include(":sample-app")
include(":sample-module")
include(":sample-libxposed")
include(":module-hongguo-lite")
