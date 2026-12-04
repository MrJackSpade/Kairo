// SPDX-License-Identifier: GPL-2.0-or-later
package com.mrjackspade.kairo.frontend

import org.json.JSONObject
import java.io.IOException
import java.util.Locale

/**
 * What a GOG installer leaves in the program's folder after its setup files are in place. GOG's
 * setup installs its own staging folders there: `__redist` (its script interpreter and the
 * redistributables it runs) and `__support` (files its script places). It then runs the actions of
 * each `goggame-<product>.script` with `{supportDir}` as `__support`, puts the game's default saves
 * (`__support/save`) in the program's folder, and removes both staging folders. Read from GOG's
 * installers and the folders they install (The Elder Scrolls: Arena, setup 1.07).
 */
internal object GogScript {
    private const val SUPPORT = "__support"
    private const val REDIST = "__redist"
    private val SCRIPT = Regex("(?i)^goggame-\\d+\\.script$")

    /** [installer]'s files and folders as its install leaves them, for [language] (every language's, for null). */
    fun apply(installer: InnoSetupInstaller, language: String?): InnoSetupInstaller {
        val files = LinkedHashMap<String, InnoSetupInstaller.Member>()
        installer.members.forEach { files[key(it.name)] = it }
        val folders = LinkedHashMap<String, String>()
        installer.directories.forEach { folders[key(it)] = it }

        for (script in installer.members.filter { SCRIPT.matches(it.name) }.sortedBy { key(it.name) }) {
            val text = installer.open(script).use { String(it.readBytes(), Charsets.UTF_8) }.removePrefix("﻿")
            val actions = JSONObject(text).optJSONArray("actions") ?: continue
            for (index in 0 until actions.length()) {
                val action = actions.getJSONObject(index)
                if (!forLanguage(action, language)) continue
                val install = action.optJSONObject("install") ?: continue // only undone at uninstall
                when (val name = install.getString("action")) {
                    "supportData" -> supportData(install.getJSONObject("arguments"), files, folders, script.name)
                    "setRegistry" -> Unit // the Windows registry, which a DOS game never reads
                    else -> throw IOException("${script.name}: its action \"$name\" is not one this can install")
                }
            }
        }

        // The files GOG's setup copies into the program's folder itself (`__support/app`), whatever
        // its scripts do: the DOSBox configurations a game's play tasks name, in Ultima VII's setup 1.0.
        for (member in files.values.toList()) {
            val relative = under(member.name, "$SUPPORT/app") ?: continue
            files[key(relative)] = member.renamed(relative)
        }
        for (folder in folders.values.toList()) {
            val relative = under(folder, "$SUPPORT/app") ?: continue
            folders.putIfAbsent(key(relative), relative)
        }

        // The game's default saves: placed where the game has no file of its own by that name.
        for (member in files.values.toList()) {
            val relative = under(member.name, "$SUPPORT/save") ?: continue
            files.putIfAbsent(key(relative), member.renamed(relative))
        }

        val staging = { path: String -> under(path, SUPPORT) != null || under(path, REDIST) != null }
        return installer.with(files.values.filter { !staging(it.name) }, folders.values.filter { !staging(it) })
    }

    /** A `supportData` action: a folder made, or a folder's or file's copy placed, at its target. */
    private fun supportData(arguments: JSONObject, files: LinkedHashMap<String, InnoSetupInstaller.Member>,
                            folders: LinkedHashMap<String, String>, script: String) {
        val target = path(arguments.getString("target"), script)
        val overwrite = arguments.optBoolean("overwrite", false)
        val source = if (arguments.has("source")) path(arguments.getString("source"), script) else null
        fun place(name: String, member: InnoSetupInstaller.Member) {
            if (overwrite || key(name) !in files) files[key(name)] = member.renamed(name)
        }
        when (val type = arguments.getString("type")) {
            "folder" -> {
                if (target.isNotEmpty()) folders.putIfAbsent(key(target), target)
                if (source == null) return
                for (member in files.values.toList()) {
                    val relative = under(member.name, source) ?: continue
                    place(if (target.isEmpty()) relative else "$target/$relative", member)
                }
            }
            "file" -> {
                val member = files[key(checkNotNull(source) { "$script: a file action names no source" })]
                    ?: throw IOException("$script: its file $source is not in the installer")
                place(target, member)
            }
            else -> throw IOException("$script: its supportData type \"$type\" is not one this can install")
        }
    }

    /** Whether [action] is one of [language]'s: every action is, for null. */
    private fun forLanguage(action: JSONObject, language: String?): Boolean {
        if (language == null) return true
        val languages = action.optJSONArray("languages") ?: return true
        return (0 until languages.length()).map { languages.getString(it) }.any { it == "*" || it.equals(language, true) }
    }

    /** A script's path as a path from the program's folder (`{app}`; `{supportDir}` is `__support` in it). */
    private fun path(text: String, script: String): String {
        val replaced = when {
            text.startsWith("{app}", true) -> text.substring(5)
            text.startsWith("{supportDir}", true) -> SUPPORT + text.substring(12)
            else -> throw IOException("$script: its path \"$text\" is not in the program's folder")
        }
        if ('{' in replaced) throw IOException("$script: its path \"$text\" names a folder this does not know")
        return replaced.split('/', '\\').filter { it.isNotEmpty() && it != "." }.joinToString("/")
    }

    /** [path] from [folder], when it is inside it. */
    private fun under(path: String, folder: String): String? =
        if (path.length > folder.length && path[folder.length] == '/' && path.startsWith(folder, true)) path.substring(folder.length + 1) else null

    private fun key(path: String) = path.lowercase(Locale.ROOT)
}
