// The modelix specific settings for modules that build an MPS plugin.
// Apply it together with `id("org.modelix.mps.plugin")` of modelix.mps-build-tools.

plugins {
    id("modelix-mps-platform")
    `maven-publish`
    id("org.cyclonedx.bom")
}

group = "org.modelix.mps"

// Publish a CycloneDX BOM of the libraries bundled in the plugin zip,
// so that consumers of the zip can scan them (the zip's POM declares no dependencies).
tasks.cyclonedxDirectBom {
    // The `lib` folder of the plugin zip is filled from this configuration.
    // Unlike `runtimeClasspath`, it leaves out the libraries MPS already bundles (e.g. the Kotlin stdlib).
    includeConfigs = listOf("intellijPlatformSandboxRuntimeClasspath")
    failOnUnresolvedDependencies = true
    xmlOutput.unsetConvention()
}

// The only publication of an MPS plugin module is the plugin zip (`publishMpsPlugin()` of modelix.mps-build-tools).
publishing.publications.withType<MavenPublication>().configureEach {
    artifact(tasks.cyclonedxDirectBom.flatMap { it.jsonOutput }) {
        classifier = "cyclonedx"
        extension = "json"
    }
}
