package com.mrjackspade.kairo.frontend

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.channels.FileChannel
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Reads every file of real Inno Setup installers (GOG's offline installers), each to its end, so
 * its size and the checksums the installer stores are checked. Runs only when KAIRO_INNO_SAMPLES
 * names a folder of them, one installer (with its `.bin` slices) per folder, optionally narrowed by
 * the KAIRO_INNO_FILTER regular expression on the folder name. With KAIRO_INNO_COMPARE set, a file
 * the folder also holds at the same path (an installed copy beside its installer) must be the same
 * bytes. Results go to build/inno-samples.txt.
 */
class InnoSetupInstallerSamplesTest {
    @Test
    fun everyFileOfEverySampleInstallerReadsWhole() {
        val root = System.getenv("KAIRO_INNO_SAMPLES")
        assumeTrue("KAIRO_INNO_SAMPLES is not set", !root.isNullOrEmpty())
        val filter = System.getenv("KAIRO_INNO_FILTER")?.takeIf { it.isNotEmpty() }?.let(::Regex)
        val compare = !System.getenv("KAIRO_INNO_COMPARE").isNullOrEmpty()
        val programs = File(root!!).listFiles().orEmpty().filter { it.isDirectory && (filter == null || filter.matches(it.name)) }
            .sortedBy { it.name }.flatMap { folder ->
                folder.listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".exe", true) }
                    .filter { file -> FileChannel.open(file.toPath()).use(InnoSetupInstaller::isInstaller) }
            }
        assertTrue("no installers under $root", programs.isNotEmpty())
        val pool = Executors.newFixedThreadPool(System.getenv("KAIRO_INNO_THREADS")?.toInt() ?: 2)
        val results = try {
            programs.map { program -> pool.submit(Callable { check(program, compare) }) }.map { it.get() }
        } finally { pool.shutdown() }
        val report = File("build/inno-samples.txt")
        report.writeText(results.joinToString("\n") + "\n")
        val failed = results.filter { it.startsWith("FAIL") }
        assertTrue("${failed.size} of ${results.size} failed:\n" + failed.joinToString("\n"), failed.isEmpty())
    }

    private fun check(program: File, compare: Boolean): String = try {
        val folder = program.parentFile
        val siblings = folder.listFiles().orEmpty().associateBy { it.name.lowercase(Locale.ROOT) }
        val opened = ArrayList<String>()
        val channel = FileChannel.open(program.toPath())
        InnoSetupInstaller.open(InnoSetupInstaller.Part(channel, channel), program.name, { name ->
            siblings[name.lowercase(Locale.ROOT)]?.let { file ->
                opened += file.name
                FileChannel.open(file.toPath()).let { InnoSetupInstaller.Part(it, it) }
            }
        }).use { installer ->
            val buffer = ByteArray(1 shl 16)
            var bytes = 0L
            var compared = 0
            installer.read { member, input ->
                val reference = if (compare) File(folder, member.name).takeIf { it.isFile }?.inputStream()?.buffered() else null
                try {
                    var position = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (reference != null) for (index in 0 until read) {
                            val expected = reference.read()
                            check(expected == (buffer[index].toInt() and 0xFF)) {
                                "${member.name} differs from the installed copy at byte ${position + index}"
                            }
                        }
                        position += read
                        bytes += read
                    }
                    if (reference != null) {
                        check(reference.read() < 0) { "${member.name} is shorter than the installed copy" }
                        compared++
                    }
                } catch (failure: Exception) {
                    throw java.io.IOException("${member.name} (${member.size} bytes): ${failure.message}", failure)
                } finally { reference?.close() }
            }
            // Each language's install, as the app makes it: files of every language's install, a
            // GOG manifest among them when every language's has one.
            val manifest = Regex("(?i)^goggame-\\d+\\.info$")
            val everyLanguage = installer.members.map { it.name.lowercase(Locale.ROOT) }.toSet()
            val perLanguage = installer.languages.map { language ->
                val chosen = FileChannel.open(program.toPath()).let { languageChannel ->
                    InnoSetupInstaller.open(InnoSetupInstaller.Part(languageChannel, languageChannel), program.name, { name ->
                        siblings[name.lowercase(Locale.ROOT)]?.let { FileChannel.open(it.toPath()).let { c -> InnoSetupInstaller.Part(c, c) } }
                    }, { language })
                }.use { it.members.map { member -> member.name } }
                check(chosen.isNotEmpty()) { "$language installs nothing" }
                check(chosen.all { it.lowercase(Locale.ROOT) in everyLanguage }) { "$language installs a file every language's install has not" }
                if (everyLanguage.any(manifest::matches)) check(chosen.any(manifest::matches)) { "$language's install has no GOG manifest" }
                "$language=${chosen.size}"
            }
            "OK   ${folder.name}/${program.name} ${installer.version} languages=${installer.languages} " +
                "${installer.members.size} files ${installer.directories.size} folders $bytes bytes " +
                "slices=${opened.distinct().size}" + (if (compare) " compared=$compared" else "") +
                " per-language=" + perLanguage.joinToString(",")
        }
    } catch (failure: Throwable) {
        "FAIL ${program.parentFile.name}/${program.name}: ${failure::class.simpleName}: ${failure.message}" +
            generateSequence(failure.cause) { it.cause }.joinToString("") { " | ${it::class.simpleName}: ${it.message}" }
    }
}
