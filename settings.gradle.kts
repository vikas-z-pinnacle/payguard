pluginManagement {
    includeBuild("build-logic")
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        // Confluent serializers and schema-registry client.
        maven("https://packages.confluent.io/maven/") {
            content { includeGroup("io.confluent") }
        }
    }
}

rootProject.name = "payguard"

include(
    "libs:events",
    "libs:common-db",
    "libs:common-web",
    "libs:common-kafka",
    "libs:common-test",
    "libs:analytics-core",
    "services:fraud-service",
    "services:ledger-service",
    "services:payment-service",
    "services:merchant-service",
    "services:notification-service",
    "services:api-gateway",
    "services:analytics-ingestor",
    "services:analytics-api",
)
