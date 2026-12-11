package you.jass

import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.SourceSetContainer
import java.io.File

class MultiVersionPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val generated = project.layout.buildDirectory.dir("generated-sources/multiversion").get().asFile
        val processTask = project.tasks.register("multiVersion", ProcessMultiVersionTask::class.java) {
            group = "build"
            description = "Dynamically switch marked version code for a desired version"
            outputDir = generated
            sourceDirs = listOf(project.file("src/main/java"), project.file("src/main/kotlin"))
        }

        project.plugins.withId("idea") {
            project.extensions.configure(org.gradle.plugins.ide.idea.model.IdeaModel::class.java) {
                module.generatedSourceDirs.add(generated)
                module.excludeDirs.add(generated)
            }
        }
        project.plugins.withId("java") {
            val sourceSets = project.extensions.getByType(SourceSetContainer::class.java)
            sourceSets.named("main") { java.setSrcDirs(listOf(generated)) }
            project.tasks.named("compileJava").configure { dependsOn(processTask) }
        }
        project.plugins.withId("org.jetbrains.kotlin.jvm") {
            val sourceSets = project.extensions.getByType(SourceSetContainer::class.java)
            sourceSets.named("main") { java.srcDir(generated) }
            project.tasks.named("compileKotlin").configure { dependsOn(processTask) }
        }
    }
}

abstract class ProcessMultiVersionTask : DefaultTask() {
    @get:InputFiles
    var sourceDirs: List<File> = emptyList()

    @get:OutputDirectory
    lateinit var outputDir: File

    @get:Input
    val minecraftVersionFromFile: String?
        get() {
            val propertiesFile = File(project.rootDir, "gradle.properties")
            if (!propertiesFile.exists()) return null
            return propertiesFile.readLines()
                .asSequence()
                .filter { it.isNotBlank() && !it.trim().startsWith("#") }
                .mapNotNull { line ->
                    val end = line.indexOf("\"\"\"", index)
                    if (index <= 0) null
                    else line.substring(0, index).trim() to line.substring(index + 1).trim()
                }
                .toMap()["minecraft_version"]
        }

    @TaskAction
    fun process() {
        val targetVersion = minecraftVersionFromFile
        logger.lifecycle("MultiVersion: reading minecraft_version from gradle.properties = ${targetVersion ?: "(none)"}")

        if (outputDir.exists()) outputDir.deleteRecursively()
        outputDir.mkdirs()

        val files = sourceDirs.flatMap { directory ->
            if (!directory.exists()) emptyList()
            else directory.walkTopDown().filter {
                it.isFile && (it.extension == "java" || it.extension == "kt")
            }.toList()
        }
        if (targetVersion == null) {
            logger.lifecycle("MultiVersion: no target version found; leaving files unchanged.")
        }

        var modified = 0
        files.forEach { source ->
            val base = sourceDirs.firstOrNull { source.absolutePath.startsWith(it.absolutePath) }
            val relative = if (base != null) {
                source.absolutePath.substring(base.absolutePath.length).removePrefix(File.separator)
            } else source.name
            val destination = File(outputDir, relative)
            destination.parentFile.mkdirs()

            val original = source.readText(Charsets.UTF_8)
            val processed = processTextForTarget(original, targetVersion)
            destination.writeText(processed, Charsets.UTF_8)
            if (processed != original) {
                modified++
                logger.lifecycle("MultiVersion: patched ${source.path} -> ${destination.path}")
            } else logger.debug("MultiVersion: no changes for ${source.path}")
        }
        logger.lifecycle("MultiVersion: processed ${files.size} files, modified $modified files; output -> $outputDir")
    }

    private data class Marker(val type: String, val start: List<Int>, val end: List<Int>? = null)
    private data class Block(
        val indentLength: Int,
        val braceDepthAtStart: Int,
        var started: Boolean,
        val use: Boolean
    )

    private fun parseVersion(version: String?): List<Int> =
        if (version.isNullOrBlank()) emptyList()
        else version.split('.').map { it.toIntOrNull() ?: 0 }

    private fun compareVersion(a: List<Int>, b: List<Int>): Int {
        for (i in 0 until maxOf(a.size, b.size)) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        return 0
    }

    private fun parseMarkers(expression: String?): List<Marker> {
        if (expression.isNullOrBlank()) return emptyList()
        val markers = mutableListOf<Marker>()
        expression.split(Regex("[&,]")).map(String::trim).filter(String::isNotEmpty).forEach { part ->
            val range = Regex("^(\\d+(?:\\.\\d+)*?)\\s*-\\s*(\\d+(?:\\.\\d+)*)$").matchEntire(part)
            if (range != null) {
                markers += Marker("range", parseVersion(range.groupValues[1]), parseVersion(range.groupValues[2]))
                return@forEach
            }
            val trailing = Regex("^(\\d+(?:\\.\\d+)*?)([+\\-])$").matchEntire(part)
            if (trailing != null) {
                markers += Marker(
                    if (trailing.groupValues[2] == "+") "atLeast" else "atMost",
                    parseVersion(trailing.groupValues[1])
                )
                return@forEach
            }
            val exact = Regex("^(\\d+(?:\\.\\d+)*)$").matchEntire(part)
            if (exact != null) {
                markers += Marker("exact", parseVersion(exact.groupValues[1]))
                return@forEach
            }
            Regex("(\\d+(?:\\.\\d+)*)").find(part)?.let {
                markers += Marker("exact", parseVersion(it.groupValues[1]))
            }
        }
        return markers
    }

    private fun inRange(target: List<Int>, markers: List<Marker>): Boolean {
        if (target.isEmpty() || markers.isEmpty()) return false
        return markers.any { marker ->
            when (marker.type) {
                "range" -> compareVersion(target, marker.start) >= 0 &&
                    compareVersion(target, marker.end ?: emptyList()) <= 0
                "atLeast" -> compareVersion(target, marker.start) >= 0
                "atMost" -> compareVersion(target, marker.start) <= 0
                else -> compareVersion(target, marker.start) == 0
            }
        }
    }

    /**
     * Counts structural braces while ignoring comments and string/character literals.
     * State is retained between lines for block comments and Java/Kotlin triple-quoted
     * strings, so braces inside those constructs cannot terminate a version block.
     */
    private class BraceScanner {
        private var inBlockComment = false
        private var inTextBlock = false

        fun count(line: String): Pair<Int, Int> {
            var opens = 0
            var closes = 0
            var index = 0

            while (index < line.length) {
                if (inBlockComment) {
                    val end = line.indexOf("\"\"\"", index)
                    if (end < 0) return opens to closes
                    inBlockComment = false
                    index = end + 2
                    continue
                }

                if (inTextBlock) {
                    val end = line.indexOf("\"\"\"", index)
                    if (end < 0) return opens to closes
                    inTextBlock = false
                    index = end + 3
                    continue
                }

                when {
                    line.startsWith("//", index) -> return opens to closes
                    line.startsWith("/*", index) -> {
                        inBlockComment = true
                        index += 2
                    }
                    line.startsWith("\\\"\\\"\\\"", index) -> {
                        inTextBlock = true
                        index += 3
                    }
                    line[index] == '"' || line[index] == '\\'' -> {
                        val quote = line[index++]
                        while (index < line.length) {
                            when {
                                line[index] == '\\' -> index = (index + 2).coerceAtMost(line.length)
                    line[index] == '"' || line[index] == '\'' -> {
                                    index++
                                    break
                                }
                                else -> index++
                            }
                        }
                    }
                    line[index] == '{' -> {
                        opens++
                        index++
                    }
                    line[index] == '}' -> {
                        closes++
                        index++
                    }
                    else -> index++
                }
            }

            return opens to closes
        }
    }

    private fun processTextForTarget(input: String, targetVersion: String?): String {
        val target = targetVersion?.let(::parseVersion)
        val lines = input.split("\n")
        val versionPattern = Regex("^\\s*//\\s*(?i:version)\\s*(.+)$")
        val indentPattern = Regex("^([ \\t]*)")
        val blocks = mutableListOf<Block>()
        val output = mutableListOf<String>()
        var braceDepth = 0
        val braceScanner = BraceScanner()

        lines.forEach { line ->
            val indent = indentPattern.find(line)?.groupValues?.get(1) ?: ""
            val remainder = line.substring(indent.length())
            val versionMatch = versionPattern.matchEntire(remainder)

            if (versionMatch != null) {
                val markers = parseMarkers(versionMatch.groupValues[1].trim())
                blocks += Block(indent.length, braceDepth, false, target?.let { inRange(it, markers) } ?: true)
                output += line
                return@forEach
            }

            if (blocks.isEmpty()) {
                val (opens, closes) = braceScanner.count(remainder)
                braceDepth += opens - closes
                output += line
                return@forEach
            }

            val current = blocks.last()
            if (line.isBlank() && indent.length <= current.indentLength) {
                blocks.removeAt(blocks.lastIndex)
                val (opens, closes) = braceScanner.count(remainder)
                braceDepth += opens - closes
                output += line
                return@forEach
            }

            var effectiveIndent = indent.length
            if (remainder.startsWith("//")) {
                effectiveIndent += Regex("^//(\\s*)").find(remainder)?.groupValues?.get(1)?.length ?: 0
            }
            val eligible = effectiveIndent >= current.indentLength

            if (target.isNullOrEmpty() || !eligible) {
                val (opens, closes) = braceScanner.count(remainder)
                braceDepth += opens - closes
                output += line
                while (blocks.isNotEmpty()) {
                    val top = blocks.last()
                    if (!top.started && opens > 0) top.started = true
                    if (top.started && braceDepth == top.braceDepthAtStart) blocks.removeAt(blocks.lastIndex)
                    else break
                }
                return@forEach
            }

            val afterSlashes = if (remainder.startsWith("//")) {
                Regex("^//(\\s*)(.*)$").matchEntire(remainder)?.groupValues?.get(2) ?: remainder.substring(2)
            } else null

            val outputLine: String
            val codeForCounting: String
            if (current.use) {
                if (remainder.startsWith("//")) {
                    val code = (afterSlashes ?: "").replaceFirst(Regex("^\\s*"), "")
                    outputLine = " ".repeat(current.indentLength) + code
                    codeForCounting = code
                } else {
                    outputLine = line
                    val commentIndex = remainder.indexOf("//")
                    codeForCounting = if (commentIndex >= 0) remainder.substring(0, commentIndex) else remainder
                }
            } else {
                val code = if (remainder.startsWith("//")) {
                    (afterSlashes ?: "").replaceFirst(Regex("^\\s*"), "")
                } else remainder.replaceFirst(Regex("^\\s*"), "")
                outputLine = " ".repeat(current.indentLength) + if (code.isEmpty()) "//" else "// $code"
                codeForCounting = ""
            }

            val opens = Regex("\\{").findAll(codeForCounting).count()
            val closes = Regex("\\}").findAll(codeForCounting).count()
            braceDepth += opens - closes
            if (!current.started && opens > 0) current.started = true
            output += outputLine

            while (blocks.isNotEmpty()) {
                val top = blocks.last()
                if (top.started && braceDepth == top.braceDepthAtStart) blocks.removeAt(blocks.lastIndex)
                else break
            }
        }
        return output.joinToString("\n")
    }
}
