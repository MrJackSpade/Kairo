// SPDX-License-Identifier: GPL-2.0-or-later
package com.mrjackspade.kairo.frontend

import com.mrjackspade.kairo.frontend.InnoSetupInstaller.Checksum
import com.mrjackspade.kairo.frontend.InnoSetupInstaller.DataEntry
import java.io.IOException
import java.util.Locale

/*
 * Which of an Inno Setup installer's files and folders go into the program's folder, ported from
 * innoextract's (1.9) cli/extract, cli/goggalaxy, setup/expression and setup/filename (Copyright (C)
 * 2011-2020 Daniel Scharrer, zlib license; see FRONTEND_NOTICES.txt). Altered: rewritten in Kotlin;
 * only `{app}` is installed; a GOG Galaxy script or a language condition that cannot be read fails.
 */
internal object Selection {
    /** What a setup installs into `{app}`: its files, its folders and its shortcuts to files there. */
    class Selected(val members: List<InnoSetupInstaller.Member>, val directories: List<String>,
                   val shortcuts: List<InnoSetupInstaller.Shortcut>)

    /**
     * The files, folders and shortcuts [setup] installs into `{app}`: those of [language] (every
     * language's, for null). A GOG setup's data is read as its Galaxy scripts give it first (Galaxy.apply).
     */
    fun select(setup: Setup, language: String?): Selected {
        val directories = LinkedHashMap<String, String>()
        for (directory in setup.directories) {
            if (directory.deleteAfterInstall || !matches(language, directory.languages)) continue
            val path = appPath(directory.name)?.takeIf { it.isNotEmpty() } ?: continue
            directories.putIfAbsent(path.lowercase(Locale.ROOT), path)
        }
        class Chosen(var file: FileEntry, var path: String)
        val chosen = LinkedHashMap<String, Chosen>()
        // The setup installs its own files in order; GOG's script then copies its files over them.
        for (file in setup.files.filter { !it.galaxy } + setup.files.filter { it.galaxy }) {
            if (file.location >= setup.dataEntries.size) continue // an external file, copied from the user's disk
            if (file.options and FileOption.DELETE_AFTER_INSTALL != 0L) continue // a temporary file
            if (file.destination.isEmpty() || !matches(language, file.languages)) continue
            val path = appPath(file.destination)?.takeIf { it.isNotEmpty() } ?: continue
            val existing = chosen[path.lowercase(Locale.ROOT)]
            if (existing == null) { chosen[path.lowercase(Locale.ROOT)] = Chosen(file, path); continue }
            val keepOld = !file.galaxy &&
                keepsOld(setup.dataEntries[existing.file.location.toInt()], file, setup.dataEntries[file.location.toInt()])
            if (!keepOld) {
                existing.file = file
                // The old file is deleted first, so the path is spelled as the new one spells it.
                if (!file.uninstallerExe) existing.path = path
            }
        }
        val members = chosen.values.map { item ->
            val entries = (listOf(item.file.location.toInt()) + item.file.additionalLocations).map { setup.dataEntries[it] }
            InnoSetupInstaller.Member(item.path, entries.sumOf { it.uncompressedSize }, entries, item.file.checksum)
        }
        // Shortcuts to files in `{app}` it names: one whose path its script computes (`{code:…}`) is to no file known here.
        val shortcuts = setup.icons.filter { matches(language, it.languages) }.mapNotNull { icon ->
            val target = icon.filename.takeIf(::namesOnlyApp)?.let(::appPath)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val folder = icon.workingDir.takeIf { it.isNotEmpty() && namesOnlyApp(it) }?.let { appPath(it) }
            val from = folder ?: target.substringBeforeLast('/', "")
            InnoSetupInstaller.Shortcut(icon.name, target, appInArguments(icon.parameters, from), folder)
        }
        return Selected(members, directories.values.toList(), shortcuts)
    }

    /** Whether [path] is in `{app}` and names no other constant (`{{` is a brace). */
    private fun namesOnlyApp(path: String) =
        path.startsWith("{app}", true) && '{' !in path.substring(5).replace("{{", "")

    /**
     * A shortcut's [parameters] with `{app}` (the program's folder) written as a path from [folder],
     * where the shortcut starts, and `{{` as the brace it stands for; other constants stay as written.
     */
    private fun appInArguments(parameters: String, folder: String): String {
        val up = folder.split('/').filter { it.isNotEmpty() }.joinToString("\\") { ".." }.ifEmpty { "." }
        // Android's regex engine (ICU) rejects an unescaped `}`, which the JVM's takes as a literal.
        return Regex("(?i)\\{\\{|\\{app\\}").replace(parameters) { if (it.value == "{{") "{" else up }
    }

    /** Whether a file of [language] (empty [expression]: of every language) is installed. */
    private fun matches(language: String?, expression: String) =
        language == null || expression.isEmpty() || expressionMatch(language, expression)

    /**
     * Whether installing [new] (its data [newData]) over a file installed to the same path (its data
     * [oldData]) leaves the old one, as Inno Setup's version and time rules decide. The installer
     * answers yes to every question it would ask.
     */
    private fun keepsOld(oldData: DataEntry, new: FileEntry, newData: DataEntry): Boolean {
        var allowTimestamp = true
        if (new.options and FileOption.IGNORE_VERSION == 0L) {
            if (oldData.versionValid) {
                allowTimestamp = false
                if (!newData.versionValid || java.lang.Long.compareUnsigned(oldData.fileVersion, newData.fileVersion) > 0) {
                    if (new.options and FileOption.PROMPT_IF_OLDER == 0L) return true
                } else if (newData.fileVersion == oldData.fileVersion && new.options and FileOption.OVERWRITE_SAME_VERSION == 0L) {
                    if (new.options and FileOption.REPLACE_SAME_VERSION_IF_CONTENTS_DIFFER != 0L &&
                        oldData.checksum.value.contentEquals(newData.checksum.value)) return true
                    if (new.options and FileOption.COMPARE_TIME_STAMP == 0L) return true
                    allowTimestamp = true
                }
            } else if (newData.versionValid) allowTimestamp = false
        }
        if (allowTimestamp && new.options and FileOption.COMPARE_TIME_STAMP != 0L) {
            if (newData.filetime == oldData.filetime) return true
            if (newData.filetime < oldData.filetime && new.options and FileOption.PROMPT_IF_OLDER == 0L) return true
        }
        return false
    }

    /**
     * [path] (an entry's destination) from the program's folder, folders joined by `/`; null when it
     * is not in `{app}`. A constant other than `{app}` inside it fails: this would not know where it is.
     */
    fun appPath(path: String): String? {
        if (!path.startsWith("{app}", ignoreCase = true)) return null
        val rest = path.substring(5)
        if (rest.isNotEmpty() && rest[0] != '\\' && rest[0] != '/') return null
        val expanded = StringBuilder()
        var at = 0
        while (at < rest.length) {
            val c = rest[at]
            when {
                c == '{' && at + 1 < rest.length && rest[at + 1] == '{' -> { expanded.append('{'); at += 2; continue }
                c == '{' -> throw IOException("$path names a folder this does not install into")
                c.code < 32 || c in "<>:\"|?*" -> expanded.append('$')
                else -> expanded.append(c)
            }
            at++
        }
        val segments = ArrayList<String>()
        for (segment in expanded.split('\\', '/')) when (segment) {
            "", "." -> Unit
            ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.size - 1)
            else -> segments += segment
        }
        return segments.joinToString("/")
    }

    /** Whether [test] (a language) satisfies [expression], Inno Setup's `and`/`or`/`not` of names. */
    fun expressionMatch(test: String, expression: String): Boolean = Evaluator(expression, test).evaluate()

    private class Evaluator(private val expression: String, private val test: String) {
        private enum class Token { END, OR, AND, NOT, LEFT, RIGHT, IDENTIFIER }
        private var at = 0
        private var token = Token.END
        private var identifier = ""

        private fun identifierStart(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c == '_' || c == '-'
        private fun identifierPart(c: Char) = identifierStart(c) || c in '0'..'9' || c == '\\'

        private fun next(): Token {
            while (at < expression.length && expression[at].code in 1..32) at++
            if (at >= expression.length) return Token.END.also { token = it }
            val c = expression[at]
            token = when {
                c == '(' -> { at++; Token.LEFT }
                c == ')' -> { at++; Token.RIGHT }
                identifierStart(c) -> {
                    val start = at++
                    while (at < expression.length && identifierPart(expression[at])) at++
                    when (val word = expression.substring(start, at)) {
                        "not" -> Token.NOT
                        "and" -> Token.AND
                        "or" -> Token.OR
                        else -> { identifier = word; Token.IDENTIFIER }
                    }
                }
                else -> throw IOException("Unexpected '$c' in the condition \"$expression\"")
            }
            return token
        }

        private fun identifierValue(lazy: Boolean): Boolean = (lazy || test == identifier).also { next() }

        private fun factor(lazy: Boolean): Boolean = when (token) {
            Token.LEFT -> {
                next()
                val result = expression(lazy)
                if (token != Token.RIGHT) throw IOException("No closing parenthesis in the condition \"$expression\"")
                next()
                result
            }
            Token.NOT -> { next(); !factor(lazy) }
            Token.IDENTIFIER -> identifierValue(lazy)
            else -> throw IOException("Unexpected token in the condition \"$expression\"")
        }

        private fun term(lazy: Boolean): Boolean {
            var result = factor(lazy)
            while (token == Token.AND) {
                next()
                result = factor(lazy || !result) && result
            }
            return result
        }

        private fun expression(lazy: Boolean, inner: Boolean = true): Boolean {
            var result = term(lazy)
            if (result && !inner) return result
            while (token == Token.OR || token == Token.IDENTIFIER) {
                if (token == Token.OR) next()
                result = term(lazy || result) || result
                if (result && !inner) return result
            }
            return result
        }

        fun evaluate(): Boolean { next(); return expression(false, false) }
    }
}

/**
 * GOG Galaxy's installers: a large file is stored as deflated parts, each a file entry whose
 * scripts name the whole file (its MD5, name and part count) and the part (its sizes); and files
 * carry their language and architecture in a script condition. Read as innoextract does by default.
 */
internal object Galaxy {
    fun isGog(setup: Setup): Boolean {
        val (publisher, publisherUrl, supportUrl, updatesUrl) = setup.publisherFields
        return publisher.contains("GOG.com", true) || publisherUrl.contains("www.gog.com", true) ||
            supportUrl.contains("www.gog.com", true) || updatesUrl.contains("www.gog.com", true)
    }

    fun apply(setup: Setup) {
        var start: FileEntry? = null
        var remaining = 0
        var hasLanguageConstraints = false
        val allLanguages = sortedSetOf<String>()
        for (file in setup.files) {
            val startInfo = call(file.beforeInstall, "before_install").ifEmpty { call(file.beforeInstall, "before_install_dependency") }
            if (startInfo.isNotEmpty()) {
                if (remaining != 0) throw IOException("GOG Galaxy file ${start!!.destination} is incomplete")
                // The name is the file's path in the program's folder, where GOG's script copies it from
                // the `{tmp}` the entry installs to (innoextract writes it to its output's top instead).
                if (startInfo.size >= 2 && startInfo[1].isNotEmpty()) file.destination = "{app}\\" + startInfo[1].replace("{", "{{")
                file.galaxy = true
                file.checksum = md5(startInfo[0]) ?: throw IOException("GOG Galaxy file ${file.destination} has no MD5: ${startInfo[0]}")
                if (startInfo.size < 3) throw IOException("GOG Galaxy file ${file.destination} has no part count")
                remaining = startInfo[2].toIntOrNull()?.coerceAtLeast(1)
                    ?: throw IOException("GOG Galaxy file ${file.destination} has a bad part count: ${startInfo[2]}")
                start = file
            }
            val partInfo = call(file.afterInstall, "after_install").ifEmpty { call(file.afterInstall, "after_install_dependency") }
            if (partInfo.isNotEmpty()) {
                val first = start
                if (remaining == 0 || first == null) throw IOException("GOG Galaxy part ${file.destination} has no file it belongs to")
                if (file.location >= setup.dataEntries.size) throw IOException("GOG Galaxy part ${file.destination} has no data")
                if (partInfo.size < 3) throw IOException("GOG Galaxy part ${file.destination} has no size")
                remaining--
                val data = setup.dataEntries[file.location.toInt()]
                // The part's own MD5 is left: the setup's checksum of its deflated data is a better one.
                data.uncompressedSize = partInfo[2].toLongOrNull()
                    ?: throw IOException("GOG Galaxy part ${file.destination} has a bad size: ${partInfo[2]}")
                data.inflate = true
                if (file !== first) {
                    file.destination = ""
                    first.additionalLocations += file.location.toInt()
                }
            } else if (startInfo.isNotEmpty()) {
                throw IOException("GOG Galaxy file ${file.destination} has no part information")
            } else if (remaining != 0) {
                throw IOException("GOG Galaxy file ${start!!.destination} is incomplete")
            }
            if (file.destination.isNotEmpty()) {
                val check = call(file.check, "check_if_install")
                if (check.isNotEmpty() && check[0].isNotEmpty()) constraints(check[0]).forEach { allLanguages += it.first }
            }
            hasLanguageConstraints = hasLanguageConstraints || file.languages.isNotEmpty()
        }
        if (remaining != 0) throw IOException("GOG Galaxy file ${start!!.destination} is incomplete")
        // The files' own constraints, as Inno Setup's, in a loop of their own so the checks above saw them as they were.
        for (file in setup.files) {
            if (file.destination.isEmpty()) continue
            val check = call(file.check, "check_if_install")
            if (check.isNotEmpty()) {
                if (check[0].isNotEmpty()) {
                    val languages = constraints(check[0])
                    // A constraint naming every language is none.
                    val all = languages.size >= allLanguages.size && allLanguages.size > 1 &&
                        allLanguages.all { known -> languages.any { !it.second && it.first == known } }
                    if (languages.isNotEmpty() && !all) {
                        file.languages = languages.joinToString(" or ") { (if (it.second) " not " else "") + it.first }
                    }
                }
                if (check.size >= 2 && check[1].isNotEmpty()) {
                    val both = FileOption.BITS32 or FileOption.BITS64
                    var architecture = 0L
                    if (check[1] != "32#64#") {
                        val architectures = constraints(check[1])
                        for ((name, negated) in architectures) {
                            if (negated && architectures.size > 1) continue
                            if (name == "32") architecture = architecture or FileOption.BITS32
                            else if (name == "64") architecture = architecture or FileOption.BITS64
                            if (negated && architectures.size <= 1) architecture = both and architecture.inv()
                        }
                        if (architecture == both) architecture = 0
                    }
                    file.options = (file.options and both.inv()) or architecture
                }
                if (file.components.isEmpty()) file.components = "game"
            }
            val dependency = call(file.check, "check_if_install_dependency")
            if (dependency.isNotEmpty() && file.components.isEmpty() && dependency[0].isNotEmpty()) file.components = dependency[0]
        }
        if (allLanguages.isNotEmpty()) {
            if (!hasLanguageConstraints) setup.languageNames.clear()
            setup.languageNames += allLanguages
        }
    }

    private fun md5(text: String): Checksum? {
        if (text.length != 32) return null
        val bytes = ByteArray(16)
        for (index in 0 until 16) {
            val high = Character.digit(text[2 * index], 16)
            val low = Character.digit(text[2 * index + 1], 16)
            if (high < 0 || low < 0) return null
            bytes[index] = ((high shl 4) or low).toByte()
        }
        return Checksum("MD5", bytes)
    }

    /** `name#name#…` constraints, each a name and whether it is negated (`!`). */
    private fun constraints(input: String): List<Pair<String, Boolean>> {
        val result = ArrayList<Pair<String, Boolean>>()
        var start = 0
        while (start < input.length) {
            while (start < input.length && input[start] in " \t\r\n") start++
            if (start >= input.length) break
            var negated = false
            if (input[start] == '!') { negated = true; start++ }
            val end = input.indexOf('#', start).let { if (it < 0) input.length else it }
            if (end != start) result += input.substring(start, end).trim() to negated
            start = end + 1
        }
        return result
    }

    /** The arguments of a script call to [name] (`name('a', 2);`); empty when [code] is no such call. */
    private fun call(code: String, name: String): List<String> {
        if (code.isEmpty()) return emptyList()
        val whitespace = " \t\r\n"
        val separators = " \t\r\n(),'"
        fun firstNot(set: String, from: Int) = (from until code.length).firstOrNull { code[it] !in set }
        fun firstOf(set: String, from: Int) = (from until code.length).firstOrNull { code[it] in set }
        fun broken(): Nothing = throw IOException("Could not read the GOG Galaxy script \"$code\"")
        val start = firstNot(whitespace, 0) ?: return emptyList()
        val end = firstOf(separators, start) ?: return emptyList()
        val parenthesis = firstNot(whitespace, end) ?: return emptyList()
        if (code[parenthesis] != '(' || code.substring(start, end) != name) return emptyList()
        val arguments = ArrayList<String>()
        var at = parenthesis + 1
        while (true) {
            at = firstNot(whitespace, at) ?: broken()
            if (code[at] == '\'') {
                at++
                val argument = StringBuilder()
                while (true) {
                    val close = code.indexOf('\'', at)
                    if (close < 0 || close + 1 == code.length) broken()
                    argument.append(code, at, close)
                    at = close + 1
                    if (code[at] == '\'') { argument.append('\''); at++ } else break
                }
                arguments += argument.toString()
            } else {
                val tokenEnd = firstOf(separators, at) ?: broken()
                arguments += code.substring(at, tokenEnd)
                at = tokenEnd
            }
            at = firstNot(whitespace, at) ?: broken()
            when (code[at]) {
                ')' -> break
                ',' -> at++
                else -> broken()
            }
        }
        return arguments
    }
}
