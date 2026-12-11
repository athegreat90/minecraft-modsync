// MAVEN_MIRROR_URL adds a repository that is searched before the public ones. CI sets it only after a transient repository
// failure (scripts/ci/gradle_retry.py) and for the disposable integration test images, because Maven Central rate-limits
// shared CI addresses. Dependency verification still checks every artifact. See docs/development/DEPENDENCY_RESOLUTION.md.
pluginManagement { includeBuild("build-logic"); repositories { System.getenv("MAVEN_MIRROR_URL")?.takeIf { it.isNotBlank() }?.let { maven(it) }; gradlePluginPortal(); mavenCentral() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { System.getenv("MAVEN_MIRROR_URL")?.takeIf { it.isNotBlank() }?.let { maven(it) }; mavenCentral() } }
rootProject.name = "minecraft-modsync"
include("modsync-domain", "modsync-protocol", "modsync-modrinth", "modsync-curseforge", "modsync-scanner", "modsync-resolver", "modsync-agent", "modsync-client", "modsync-client-tui", "modsync-server", "modsync-test-fixtures")
