plugins { id("evilo.plugin.guest") }

kotlin {
    sourceSets.commonMain.dependencies {
        implementation(projects.eviloPluginAo3Core)
    }
}
