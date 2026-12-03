// See MAVEN_MIRROR_URL in the root settings. The plugin portal redirects Maven Central artifacts to Central, so the mirror comes first.
pluginManagement { repositories { System.getenv("MAVEN_MIRROR_URL")?.takeIf { it.isNotBlank() }?.let { maven(it) }; gradlePluginPortal() } }
dependencyResolutionManagement { repositories { System.getenv("MAVEN_MIRROR_URL")?.takeIf { it.isNotBlank() }?.let { maven(it) }; gradlePluginPortal(); mavenCentral() } }
rootProject.name = "build-logic"
