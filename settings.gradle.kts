// =============================================================================
// Hibernia Economy monorepo — single root Gradle build.
//
// One settings file, one wrapper, one build graph. Every JVM project is a
// subproject here; cross-project dependencies are wired with project(...) deps
// (see each build.gradle.kts), so nothing is resolved from a remote snapshot.
//
// Excluded on purpose:
//   * economy-explorer  — Node/npm + Next.js, not a JVM build.
//   * realty — separate Cloud plugin and build.
// =============================================================================

// build-logic is an included build that provides the io.paradaux.*-conventions
// plugins (the shared plugin-build boilerplate). Including it under
// pluginManagement makes those plugins applyable by id, without a version, in
// any subproject's plugins { } block.
pluginManagement {
    includeBuild("build-logic")
}

rootProject.name = "hibernia-economy"

// Use the checked-out command framework while preparing its release. A source
// checkout without the new SPI must resolve the matching published artifact.
val localFramework = file("hibernia-framework/src/main/java/io/paradaux/hibernia/framework/commander/spi/RouteVisibility.java")
if (localFramework.isFile && !providers.gradleProperty("useMavenLocal").isPresent) {
    includeBuild("hibernia-framework")
}

include(":common")

// Shared test-kit: startup + message-key assertions consumed by the Paper plugins
// as testImplementation(project(":test-support")). Not shaded, never a runtime dep.
include(":test-support")

include(":treasury")
include(":treasury:treasury-api")

include(":business")
include(":business:business-api")

include(":treasury-api-plugin")
include(":treasury-rest-api")
include(":economy-flyway")

// ChestShop: a single plugin module that shades straight to chestshop-<version>.jar. The
// old per-server-version adapter modules, the assemble module, and the former
// `:chestshop:plugin` nesting were folded into this one module when the core
// moved to a single modern (26.3) baseline.
include(":chestshop")
