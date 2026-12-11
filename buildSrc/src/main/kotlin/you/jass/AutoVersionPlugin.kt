package you.jass

import groovy.json.JsonSlurper
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Properties

open class AutoVersionExtension {
    var modVersion: String? = null
    var mavenGroup: String? = null
    var archivesBaseName: String? = null
    var minecraftVersion: String? = null
    var yarnMappings: String? = null
    var loaderVersion: String? = null
    var fabricVersion: String? = null
}

class AutoVersionPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        project.extensions.create("autoversion", AutoVersionExtension::class.java)

        val autoTask = project.tasks.register("autoVersion") {
            group = "build"
            description = "Dynamically update gradle properties for a desired version"

            doLast {
                val ext = project.extensions.getByType(AutoVersionExtension::class.java)
                var targetMc: String? = ext.minecraftVersion?.takeIf { it.isNotBlank() }
                if (targetMc.equals("auto", ignoreCase = true)) {
                    targetMc = project.findProperty("targetVersion")?.toString()
                } else if (targetMc == null) {
                    targetMc = project.findProperty("targetVersion")?.toString()
                }

                val needFabricMeta =
                    ext.yarnMappings.equals("auto", ignoreCase = true) ||
                    ext.loaderVersion.equals("auto", ignoreCase = true)
                val needFabricApi = ext.fabricVersion.equals("auto", ignoreCase = true)

                if ((needFabricMeta || needFabricApi) && targetMc.isNullOrBlank()) {
                    throw GradleException("please set a minecraft version")
                }

                var resolvedMappings: String? = null
                var resolvedLoader: String? = null
                var resolvedFabric: String? = null

                if (needFabricMeta) {
                    project.logger.lifecycle("autoversion: resolving fabric meta $targetMc")
                    val meta = fetchFabricMetaFor(targetMc!!)
                    resolvedMappings = meta["mappings"]
                    resolvedLoader = meta["loader"]
                }
                if (needFabricApi) {
                    project.logger.lifecycle("autoversion: resolving fabric api $targetMc")
                    resolvedFabric = fetchFabricApiFor(targetMc!!)
                }

                val backupsDir = project.file("${project.layout.buildDirectory.get().asFile}/gradle-presets")
                backupsDir.mkdirs()
                val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
                val backupFile = project.file("${backupsDir}/gradle.properties.bak.$timestamp")
                val propsFile = project.file("gradle.properties")
                val existing = Properties()

                if (propsFile.exists()) {
                    propsFile.inputStream().use { existing.load(it) }
                    propsFile.copyTo(backupFile)
                    project.logger.lifecycle("autoversion: backup ${backupFile.name}")
                }

                val merged = Properties().apply { putAll(existing) }

                fun putIfNotNull(key: String, value: String?) {
                    if (!value.isNullOrBlank()) merged.setProperty(key, value)
                }

                ext.minecraftVersion?.let { configured ->
                    if (configured.equals("auto", ignoreCase = true)) {
                        if (!targetMc.isNullOrBlank()) merged.setProperty("minecraft_version", targetMc)
                    } else merged.setProperty("minecraft_version", configured)
                }
                ext.yarnMappings?.let { configured ->
                    if (configured.equals("auto", ignoreCase = true)) {
                        if (!resolvedMappings.isNullOrBlank()) merged.setProperty("yarn_mappings", resolvedMappings)
                    } else merged.setProperty("yarn_mappings", configured)
                }
                // Unobfuscated versions have no Yarn mappings; remove stale values from older targets.
                if (needFabricMeta && resolvedMappings.isNullOrBlank()) merged.remove("yarn_mappings")

                ext.loaderVersion?.let { configured ->
                    if (configured.equals("auto", ignoreCase = true)) {
                        if (!resolvedLoader.isNullOrBlank()) merged.setProperty("loader_version", resolvedLoader)
                    } else merged.setProperty("loader_version", configured)
                }
                ext.fabricVersion?.let { configured ->
                    if (configured.equals("auto", ignoreCase = true)) {
                        if (!resolvedFabric.isNullOrBlank()) merged.setProperty("fabric_version", resolvedFabric)
                    } else merged.setProperty("fabric_version", configured)
                }

                putIfNotNull("mod_version", ext.modVersion)
                putIfNotNull("maven_group", ext.mavenGroup)

                val archivesBase = ext.archivesBaseName
                    ?: merged.getProperty("archives_base_name")
                    ?: "mod"
                val mcForName = merged.getProperty("minecraft_version") ?: targetMc ?: "unknown"
                merged.setProperty("archives_base_name", archivesBase)

                var modVersion = merged.getProperty("mod_version") ?: ""
                if (modVersion.isNotEmpty() && mcForName.isNotEmpty() && !modVersion.contains("+")) {
                    modVersion = "$modVersion+$mcForName"
                    merged.setProperty("mod_version", modVersion)
                }

                val output = StringBuilder()
                output.append("# Gradle Memory\n")
                output.append("org.gradle.jvmargs=-Xmx1G\n\n")
                output.append("# Mod Properties\n")
                merged.getProperty("mod_version")?.let { output.append("mod_version=$it\n") }
                merged.getProperty("maven_group")?.let { output.append("maven_group=$it\n") }
                merged.getProperty("archives_base_name")?.let { output.append("archives_base_name=$it\n") }
                merged.getProperty("minecraft_version")?.let { output.append("minecraft_version=$it\n") }
                merged.getProperty("yarn_mappings")?.let { output.append("yarn_mappings=$it\n\n") }
                output.append("# Fabric Properties\n")
                merged.getProperty("loader_version")?.let { output.append("loader_version=$it\n") }
                merged.getProperty("fabric_version")?.let { output.append("fabric_version=$it\n") }
                while (output.isNotEmpty() && output[output.length - 1] == '\n') {
                    output.setLength(output.length - 1)
                }
                propsFile.writeText(output.toString(), Charsets.UTF_8)
                project.logger.lifecycle("autoversion: wrote properties ${propsFile.name}")
            }
        }

        project.plugins.withId("java") {
            project.tasks.named("compileJava").configure { dependsOn(autoTask) }
        }
        project.plugins.withId("org.jetbrains.kotlin.jvm") {
            project.tasks.named("compileKotlin").configure { dependsOn(autoTask) }
        }
        project.tasks.matching { it.name == "processResources" }.configureEach { dependsOn(autoTask) }
        project.tasks.matching { it.name == "build" }.configureEach { dependsOn(autoTask) }
    }

    companion object {
        private fun readUrl(url: String): String {
            val connection = URL(url).openConnection()
            connection.setRequestProperty("User-Agent", "Gradle/AutoVersionPlugin")
            return connection.getInputStream().bufferedReader(Charsets.UTF_8).use { it.readText() }
        }

        @Suppress("UNCHECKED_CAST")
        fun fetchFabricMetaFor(mcVersion: String): Map<String, String?> {
            val encoded = URLEncoder.encode(mcVersion, "UTF-8")
            var parsed = JsonSlurper().parseText(
                readUrl("https://meta.fabricmc.net/v1/versions/loader/$encoded")
            ) as? List<Map<String, Any?>>

            if (!parsed.isNullOrEmpty()) {
                val first = parsed[0]
                val loader = (first["loader"] as? Map<*, *>)?.get("version")?.toString()
                val mappings = (first["mappings"] as? Map<*, *>)?.get("version")?.toString()
                return mapOf("loader" to loader, "mappings" to mappings)
            }

            // New unobfuscated game versions have no Yarn mappings.
            parsed = JsonSlurper().parseText(
                readUrl("https://meta.fabricmc.net/v2/versions/loader/$encoded")
            ) as? List<Map<String, Any?>>
            if (parsed.isNullOrEmpty()) throw GradleException("no fabric loader data for $mcVersion")

            val loader = (parsed[0]["loader"] as? Map<*, *>)?.get("version")?.toString()
                ?: throw GradleException("no fabric loader data for $mcVersion")
            return mapOf("loader" to loader, "mappings" to null)
        }

        @Suppress("UNCHECKED_CAST")
        fun fetchFabricApiFor(mcVersion: String): String {
            val gameVersions = URLEncoder.encode("[\"$mcVersion\"]", "UTF-8")
            val loaders = URLEncoder.encode("[\"fabric\"]", "UTF-8")
            val url = "https://api.modrinth.com/v2/project/fabric-api/version?game_versions=$gameVersions&loaders=$loaders"
            val versions = JsonSlurper().parseText(readUrl(url)) as? List<Map<String, Any?>>
            if (versions.isNullOrEmpty()) throw GradleException("no fabric-api versions for $mcVersion")
            val selected = versions.firstOrNull { it["version_type"] == "release" } ?: versions[0]
            return selected["version_number"]?.toString()
                ?: throw GradleException("no fabric-api versions for $mcVersion")
        }
    }
}
