// SPDX-License-Identifier: GPL-2.0-or-later
package com.mrjackspade.kairo.frontend

import com.mrjackspade.kairo.frontend.InnoSetupInstaller.Checksum
import com.mrjackspade.kairo.frontend.InnoSetupInstaller.Compression
import com.mrjackspade.kairo.frontend.InnoSetupInstaller.DataEntry
import com.mrjackspade.kairo.frontend.InnoSetupInstaller.Filter
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.util.zip.CRC32

/*
 * Inno Setup's headers and the entries InnoSetupInstaller needs, ported from innoextract's setup/
 * and stream/block (1.9, with its later 6.3 and 6.4 support; Copyright (C) 2011-2020 Daniel
 * Scharrer, zlib license; see FRONTEND_NOTICES.txt). Altered: rewritten in Kotlin for setup data
 * 5.0.0 to 6.4.x; entries the installer's files do not need are read past, not kept.
 */

private fun v(a: Int, b: Int, c: Int, d: Int = 0) = (a shl 24) or (b shl 16) or (c shl 8) or d

/** A header string, still in the bytes the installer stores. */
private class Raw(val bytes: ByteArray)

/** A file entry: where it goes, its conditions, its data entry and its options. */
internal class FileEntry(var destination: String, var components: String, val tasks: String, var languages: String,
                         val check: String, val afterInstall: String, val beforeInstall: String, val location: Long,
                         var options: Long, val uninstallerExe: Boolean) {
    /** A GOG Galaxy file's whole-file checksum, and the data entries of its other parts. */
    var checksum: Checksum? = null
    val additionalLocations = ArrayList<Int>()

    /** Whether GOG's script puts this file in place (from its parts), after the setup's own files. */
    var galaxy = false
}

internal class DirectoryEntry(val name: String, val languages: String, val deleteAfterInstall: Boolean)

/** A shortcut the setup makes ([Icons]): its name, the file it starts, its parameters, its working folder and language condition. */
internal class IconEntry(val name: String, val filename: String, val parameters: String, val workingDir: String, val languages: String)

/** The setup data read: what InnoSetupInstaller needs of its header and entries. */
internal class Setup(
    val version: Int,
    /** The program's name (AppName), as written: it can hold constants (`{cm:…}`; `{{` is a brace). */
    val appName: String,
    /** The folder it installs to by default (DefaultDirName), as written, such as `{sd}\GOG Games\Darklands`. */
    val defaultDirName: String,
    val baseFilename: String,
    val slicesPerDisk: Int,
    /** The publisher, its site, its support site and its updates site, as GOG's installers name GOG. */
    val publisherFields: List<String>,
    val languageNames: MutableList<String>,
    val directories: List<DirectoryEntry>,
    val files: List<FileEntry>,
    val icons: List<IconEntry>,
    val dataEntries: List<DataEntry>
) {
    companion object {
        /** Versions whose data version some installers kept while their format changed (innoextract's list). */
        private val AMBIGUOUS = setOf(v(5, 3, 10), v(5, 4, 2), v(5, 5, 0), v(5, 5, 7), v(5, 5, 7, 1))

        /** Every version's value and whether it is Unicode, in order, as innoextract's next() steps through them. */
        private val ORDER: List<Pair<Int, Boolean>> = listOf(false, true).flatMap { unicode ->
            listOf(v(5, 0, 0), v(5, 0, 1), v(5, 0, 3), v(5, 0, 4), v(5, 1, 0), v(5, 1, 2), v(5, 1, 7), v(5, 1, 10),
                v(5, 1, 13), v(5, 2, 0), v(5, 2, 1), v(5, 2, 3), v(5, 2, 5), v(5, 3, 0), v(5, 3, 3), v(5, 3, 5),
                v(5, 3, 6), v(5, 3, 7), v(5, 3, 8), v(5, 3, 9), v(5, 3, 10), v(5, 3, 10, 1), v(5, 4, 2), v(5, 4, 2, 1),
                v(5, 5, 0), v(5, 5, 0, 1), v(5, 5, 6), v(5, 5, 7), v(5, 5, 7, 1), v(5, 6, 0), v(5, 6, 2),
                v(6, 0, 0), v(6, 1, 0), v(6, 3, 0), v(6, 4, 0), v(6, 4, 0, 1))
                .filter { unicode || it < v(6, 0, 0) }.filter { !unicode || it >= v(5, 2, 5) }.map { it to unicode }
        }.sortedBy { it.first }

        private fun next(value: Int, unicode: Boolean): Int? =
            ORDER.firstOrNull { it.first > value && it.second == unicode }?.first

        /**
         * The setup data at [position] in [program] (after its version line), read as [listed]. Some
         * versions did not change the data version when the format did: those are read as each
         * version after them in turn until one reads without a warning, as innoextract does.
         */
        fun load(program: FileChannel, position: Long, listed: Int, unicode: Boolean, line: String): Setup {
            var version = listed
            var ambiguous = version in AMBIGUOUS
            var firstWarned: Int? = null
            var firstFailure: Throwable? = null
            while (true) {
                val reader = Reader(version, unicode)
                val result = runCatching { reader.load(program, position) }
                result.getOrNull()?.let { setup ->
                    if (reader.warnings == 0) return setup
                    if (firstWarned == null) firstWarned = version
                }
                if (firstFailure == null) firstFailure = result.exceptionOrNull()
                val following = next(version, unicode)
                if (!ambiguous || following == null) {
                    // None read cleanly: the first that read at all, warnings and all, as innoextract reports it.
                    firstWarned?.let { return Reader(it, unicode).load(program, position) }
                    throw IOException("$line could not be read: ${(firstFailure ?: result.exceptionOrNull())?.message}",
                        firstFailure ?: result.exceptionOrNull())
                }
                version = following
                ambiguous = version in AMBIGUOUS
            }
        }
    }

    /** One reading of the setup data as one version. */
    private class Reader(private val version: Int, private val unicode: Boolean) {
        var warnings = 0
        private lateinit var input: InputStream
        private var charset: Charset = Charsets.UTF_16LE

        private fun at(a: Int, b: Int, c: Int, d: Int = 0) = version >= v(a, b, c, d)

        /** What is being read, named in a failure. */
        private var stage = "the header"

        fun load(program: FileChannel, position: Long): Setup = try {
            read(program, position)
        } catch (failure: IOException) {
            throw IOException("${failure.message} (reading ${stage} as ${name(version)})", failure)
        }

        private fun <T> entries(count: Int, what: String, entry: () -> T): List<T> =
            (0 until count).map { index -> stage = "$what ${index + 1} of $count"; entry() }

        private fun read(program: FileChannel, position: Long): Setup {
            val (first, second) = block(program, position)
            input = first
            val header = header()
            val languages = entries(header.languageCount, "language") { language() }
            charset = when {
                unicode -> Charsets.UTF_16LE
                languages.isEmpty() -> charset(1252)
                else -> charset(if (languages.any { it.second == 1252 }) 1252 else languages[0].second)
            }
            val publisherFields = header.publisherFields.map { decode(it.bytes) }
            val baseFilename = decode(header.baseFilename.bytes)
            val appName = decode(header.appName.bytes)
            val defaultDirName = decode(header.defaultDirName.bytes)
            entries(header.messageCount, "message") { message(languages.size) }
            entries(header.permissionCount, "permission") { binary() }
            entries(header.typeCount, "type") { type() }
            entries(header.componentCount, "component") { component() }
            entries(header.taskCount, "task") { task() }
            val directories = entries(header.directoryCount, "directory") { directory() }
            val files = entries(header.fileCount, "file") { file() }
            val icons = entries(header.iconCount, "icon") { icon() }
            entries(header.iniCount, "INI entry") { ini() }
            entries(header.registryCount, "registry entry") { registry() }
            entries(header.deleteCount, "delete entry") { delete() }
            entries(header.uninstallDeleteCount, "uninstall delete entry") { delete() }
            entries(header.runCount, "run entry") { run() }
            entries(header.uninstallRunCount, "uninstall run entry") { run() }
            stage = "the wizard images"
            wizardAndDecompressor(header)
            requireEnd(input, "unknown data at end of primary header stream")
            stage = "the data entries' block"
            input = block(program, second).first
            val data = entries(header.dataEntryCount, "data entry") { dataEntry(header.compression) }
            requireEnd(input, "unknown data at end of secondary header stream")
            return Setup(version, appName, defaultDirName, baseFilename, header.slicesPerDisk, publisherFields,
                languages.map { it.first }.toMutableList(), directories, files, icons, data)
        }

        private fun name(value: Int) = listOf(value ushr 24, (value ushr 16) and 0xFF, (value ushr 8) and 0xFF)
            .joinToString(".") + ((value and 0xFF).takeIf { it != 0 }?.let { ".$it" } ?: "") + if (unicode) " (u)" else ""

        private class Header(val appName: Raw, val defaultDirName: Raw, val publisherFields: List<Raw>, val baseFilename: Raw, val languageCount: Int,
                             val messageCount: Int, val permissionCount: Int, val typeCount: Int, val componentCount: Int,
                             val taskCount: Int, val directoryCount: Int, val fileCount: Int, val dataEntryCount: Int,
                             val iconCount: Int, val iniCount: Int, val registryCount: Int, val deleteCount: Int,
                             val uninstallDeleteCount: Int, val runCount: Int, val uninstallRunCount: Int,
                             val slicesPerDisk: Int, val compression: Compression, val encryptionUsed: Boolean)

        private fun header(): Header {
            val appName = Raw(binary())
            binary() // versioned name
            binary() // app ID
            binary() // copyright
            val publisher = Raw(binary())
            val publisherUrl = Raw(binary())
            if (at(5, 1, 13)) binary() // support phone
            val supportUrl = Raw(binary())
            val updatesUrl = Raw(binary())
            binary() // app version
            val defaultDirName = Raw(binary())
            binary() // default group name
            val baseFilename = Raw(binary())
            if (!at(5, 2, 5)) { binary(); binary(); binary() } // license, info before, info after
            binary(); binary(); binary() // uninstall files dir, uninstall name, uninstall icon
            binary() // app mutex
            binary(); binary() // default user name, organisation
            binary() // default serial
            if (!at(5, 2, 5)) binary() // compiled code
            binary(); binary(); binary(); binary() // readme, contact, comments, modify path
            if (at(5, 3, 8)) binary() // create uninstall registry key
            if (at(5, 3, 10)) binary() // uninstallable
            if (at(5, 5, 0)) binary() // close applications filter
            if (at(5, 5, 6)) binary() // setup mutex
            if (at(5, 6, 1)) { binary(); binary() } // changes environment, changes associations
            if (at(6, 3, 0)) { binary(); binary() } // architectures allowed, installed in 64-bit mode (expressions)
            if (at(5, 2, 5)) { binary(); binary(); binary() } // license, info before, info after
            if (at(5, 2, 1) && !at(5, 3, 10)) binary() // uninstaller signature
            if (at(5, 2, 5)) binary() // compiled code
            if (!unicode) bytes(32) // lead bytes
            val languageCount = count()
            val messageCount = count()
            val permissionCount = count()
            val typeCount = count()
            val componentCount = count()
            val taskCount = count()
            val directoryCount = count()
            val fileCount = count()
            val dataEntryCount = count()
            val iconCount = count()
            val iniCount = count()
            val registryCount = count()
            val deleteCount = count()
            val uninstallDeleteCount = count()
            val runCount = count()
            val uninstallRunCount = count()
            winver()
            if (!at(6, 4, 0, 1)) { u32(); u32() } // back colors
            if (!at(5, 5, 7)) u32() // image back color
            if (!at(5, 0, 4)) u32() // small image back color
            if (at(6, 0, 0)) { enumeration(2); u32(); u32() } // wizard style, resize percentages
            if (at(5, 5, 7)) enumeration(3) // image alpha format
            bytes(if (at(6, 4, 0)) 4 else if (at(5, 3, 9)) 20 else 16) // password hash
            bytes(if (at(6, 4, 0)) 44 else 8) // password salt
            u64() // extra disk space required
            val slicesPerDisk = u32().toInt()
            enumeration(3) // uninstall log mode
            enumeration(3) // dir exists warning
            enumeration(if (at(5, 3, 7)) 4 else 3) // privileges required
            if (at(5, 7, 0)) flags(2) // privileges required overrides
            enumeration(3); enumeration(3) // show language dialog, language detection
            val methods = if (at(5, 3, 9)) {
                listOf(Compression.STORED, Compression.ZLIB, Compression.BZIP2, Compression.LZMA1, Compression.LZMA2)
            } else listOf(Compression.STORED, Compression.ZLIB, Compression.BZIP2, Compression.LZMA1)
            val method = enumeration(methods.size).let { methods.getOrNull(it) ?: Compression.UNKNOWN }
            // Architectures: flags until 6.3.0, which keeps them as the expressions above.
            if (at(6, 3, 0)) Unit else if (at(5, 6, 0)) { flags(5); flags(5) } else if (at(5, 1, 0)) { flags(4); flags(4) }
            if (at(5, 2, 1) && !at(5, 3, 10)) { u32(); u32() } // signed uninstaller size and checksum
            if (at(5, 3, 3)) { enumeration(3); enumeration(3) } // disable dir page, disable program group page
            if (at(5, 5, 0)) u64() else if (at(5, 3, 6)) u32() // uninstall display size
            if (version == v(5, 3, 10, 1) || version == v(5, 4, 2, 1) || version == v(5, 5, 0, 1)) u8()
            val options = ArrayList<String>()
            options += "DisableStartupPrompt"
            if (!at(5, 3, 10)) options += "Uninstallable"
            options += "CreateAppDir"
            if (!at(5, 3, 3)) options += "DisableDirPage"
            if (!at(5, 3, 3)) options += "DisableProgramGroupPage"
            options += listOf("AllowNoIcons", "AlwaysRestart", "AlwaysUsePersonalGroup")
            if (!at(6, 4, 0, 1)) options += listOf("WindowVisible", "WindowShowCaption", "WindowResizable", "WindowStartMaximized")
            options += listOf("EnableDirDoesntExistWarning", "Password", "AllowRootDirectory", "DisableFinishedPage")
            if (!at(5, 6, 1)) options += "ChangesAssociations"
            if (!at(5, 3, 8)) options += "CreateUninstallRegKey"
            options += "UsePreviousAppDir"
            if (!at(6, 4, 0, 1)) options += "BackColorHorizontal"
            options += listOf("UsePreviousGroup", "UpdateUninstallLogAppName",
                "UsePreviousSetupType", "DisableReadyMemo", "AlwaysShowComponentsList", "FlatComponentsList",
                "ShowComponentSizes", "UsePreviousTasks", "DisableReadyPage", "AlwaysShowDirOnReadyPage",
                "AlwaysShowGroupOnReadyPage", "AllowUNCPath", "UserInfoPage", "UsePreviousUserInfo",
                "UninstallRestartComputer", "RestartIfNeededByRun", "ShowTasksTreeLines", "AllowCancelDuringInstall",
                "WizardImageStretch", "AppendDefaultDirName", "AppendDefaultGroupName", "EncryptionUsed")
            if (at(5, 0, 4) && !at(5, 6, 1)) options += "ChangesEnvironment"
            if (at(5, 1, 7) && !unicode) options += "ShowUndisplayableLanguages"
            if (at(5, 1, 13)) options += "SetupLogging"
            if (at(5, 2, 1)) options += "SignedUninstaller"
            if (at(5, 3, 8)) options += "UsePreviousLanguage"
            if (at(5, 3, 9)) options += "DisableWelcomePage"
            if (at(5, 5, 0)) options += listOf("CloseApplications", "RestartApplications", "AllowNetworkDrive")
            if (at(5, 5, 7)) options += "ForceCloseApplications"
            if (at(6, 0, 0)) options += listOf("AppNameHasConsts", "UsePreviousPrivileges", "WizardResizable")
            if (at(6, 3, 0)) options += "UninstallLogging"
            val set = flagReader(options.size)
            val encryptionUsed = set and (1L shl options.indexOf("EncryptionUsed")) != 0L
            return Header(appName, defaultDirName, listOf(publisher, publisherUrl, supportUrl, updatesUrl), baseFilename,
                languageCount, messageCount,
                permissionCount, typeCount, componentCount, taskCount, directoryCount, fileCount, dataEntryCount, iconCount,
                iniCount, registryCount, deleteCount, uninstallDeleteCount, runCount, uninstallRunCount, slicesPerDisk,
                method, encryptionUsed)
        }

        /** A language: its name (decoded as Windows-1252, as innoextract's ASCII names are) and its codepage. */
        private fun language(): Pair<String, Int> {
            // The name the setup's language conditions use: UTF-16 in a Unicode setup, like its other strings.
            val name = String(binary(), if (unicode) Charsets.UTF_16LE else Charsets.ISO_8859_1)
            binary() // language name
            if (version == v(5, 5, 7, 1)) binary()
            binary(); binary(); binary(); binary() // dialog, title, welcome and copyright fonts
            binary() // data
            binary(); binary(); binary() // license, info before, info after
            u32() // language ID
            val codepage = if (!unicode) u32().toInt().let { if (it == 0) 1252 else it } else 1200
            u32(); u32(); u32(); u32() // font sizes
            if (version == v(5, 5, 7, 1)) u32()
            if (at(5, 2, 3)) u8() // right to left
            return name to codepage
        }

        private fun message(languages: Int) {
            binary(); binary()
            val language = i32()
            if (language >= 0 && language >= languages && languages > 0) warnings++
        }

        private fun type() {
            binary(); binary(); binary(); binary() // name, description, languages, check
            winver()
            flags(1)
            enumeration(4)
            u64()
        }

        private fun component() {
            binary(); binary(); binary(); binary(); binary() // name, description, types, languages, check
            u64(); i32(); u8() // extra disk space, level, used
            winver()
            flags(5)
            u64()
        }

        private fun task() {
            repeat(6) { binary() } // name, description, group description, components, languages, check
            i32(); u8() // level, used
            winver()
            flagReader(5)
        }

        private class Conditions(val components: String, val tasks: String, val languages: String, val check: String,
                                 val afterInstall: String, val beforeInstall: String)

        private fun conditions() = Conditions(text(), text(), text(), text(), text(), text())

        private fun directory(): DirectoryEntry {
            val name = text()
            val conditions = conditions()
            u32() // attributes
            winver()
            i16() // permission
            val options = flags(if (at(5, 2, 0)) 5 else 3)
            return DirectoryEntry(name, conditions.languages, options and 2L != 0L)
        }

        private fun file(): FileEntry {
            binary() // source
            val destination = text()
            binary() // install font name
            if (at(5, 2, 5)) binary() // strong assembly name
            val conditions = conditions()
            winver()
            val location = u32()
            u32() // attributes
            u64() // external size
            i16() // permission
            val names = ArrayList(FILE_FLAGS_BASE)
            if (at(5, 0, 3)) names += "UninsNoSharedFilePrompt"
            if (at(5, 1, 0)) names += "CreateAllSubDirs"
            if (at(5, 1, 2)) names += listOf("Bits32", "Bits64")
            if (at(5, 2, 0)) names += listOf("ExternalSizePreset", "SetNtfsCompression", "UnsetNtfsCompression")
            if (at(5, 2, 5)) names += "GacInstall"
            val read = flagReader(names.size)
            // Options by name, so the 5.x layouts agree on one numbering (FileOption).
            var options = 0L
            names.forEachIndexed { index, name -> if (read and (1L shl index) != 0L) options = options or FileOption.bit(name) }
            val type = enumeration(2)
            return FileEntry(destination, conditions.components, conditions.tasks, conditions.languages, conditions.check,
                conditions.afterInstall, conditions.beforeInstall, location, options, type == 1)
        }

        private fun icon(): IconEntry {
            val name = text()
            val filename = text()
            val parameters = text()
            val workingDir = text()
            binary(); binary() // icon file, comment
            val conditions = conditions()
            if (at(5, 3, 5)) binary() // app user model ID
            if (at(6, 1, 0)) bytes(16) // toast activator CLSID
            winver()
            i32(); i32() // icon index, show command
            enumeration(3) // close on exit
            u16() // hotkey
            var count = 3
            if (at(5, 0, 3) && !at(6, 3, 0)) count++ // FolderShortcut
            if (at(5, 4, 2)) count++
            if (at(5, 5, 0)) count++
            if (at(6, 1, 0)) count++
            flagReader(count)
            return IconEntry(name, filename, parameters, workingDir, conditions.languages)
        }

        private fun ini() {
            repeat(4) { binary() } // file, section, key, value
            conditions()
            winver()
            flags(5)
        }

        private fun registry() {
            binary(); binary(); binary() // key, name, value
            conditions()
            winver()
            u32() // hive
            i16() // permission
            enumeration(if (at(5, 2, 5)) 7 else 6)
            flagReader(if (at(5, 1, 0)) 12 else 10)
        }

        private fun delete() {
            binary()
            conditions()
            winver()
            enumeration(3)
        }

        private fun run() {
            repeat(5) { binary() } // name, parameters, working dir, run once ID, status message
            if (at(5, 1, 13)) binary() // verb
            binary() // description
            conditions()
            winver()
            i32() // show command
            enumeration(3) // wait
            var count = 7
            if (at(5, 1, 10)) count += 2
            if (at(5, 2, 0)) count++
            if (at(6, 1, 0)) count++
            if (at(6, 3, 0)) count++ // LogOutput
            flagReader(count)
        }

        private fun wizardAndDecompressor(header: Header) {
            repeat(2) { // wizard images, small wizard images
                val count = if (at(5, 6, 0)) count() else 1
                repeat(count) { binary() }
            }
            if (header.compression == Compression.BZIP2 || header.compression == Compression.ZLIB) binary() // decompressor DLL
            if (header.encryptionUsed && !at(6, 4, 0)) binary() // decrypt DLL
        }

        private fun dataEntry(compression: Compression): DataEntry {
            val firstSlice = u32()
            u32() // last slice
            val chunkOffset = u32()
            val fileOffset = u64()
            val fileSize = u64()
            val chunkSize = u64()
            val checksum = when {
                at(6, 4, 0) -> Checksum("SHA-256", bytes(32))
                at(5, 3, 9) -> Checksum("SHA-1", bytes(20))
                else -> Checksum("MD5", bytes(16))
            }
            val filetime = i64()
            if (filetime < 0x19DB1DED53E8000L) warnings++
            val fileVersion = (u32() shl 32) or u32()
            var count = 8
            if (at(5, 1, 13)) count++
            if (at(5, 5, 7) && !at(6, 3, 0)) count += 2 // Sign, SignOnce
            val options = flagReader(count)
            if (at(6, 3, 0)) enumeration(4) // sign mode
            // VersionInfoValid, VersionInfoNotValid, TimeStampInUTC, IsUninstallerExe, CallInstructionOptimized,
            // Touch, ChunkEncrypted, ChunkCompressed, …
            val callOptimized = options and (1L shl 4) != 0L
            val encrypted = options and (1L shl 6) != 0L
            val compressed = options and (1L shl 7) != 0L
            val filter = when {
                !callOptimized -> Filter.NONE
                !at(5, 2, 0) -> Filter.CALL_4108
                !at(5, 3, 9) -> Filter.CALL_5200
                else -> Filter.CALL_5309
            }
            return DataEntry(firstSlice.toInt(), chunkOffset, chunkSize, fileOffset, fileSize, checksum,
                if (compressed) compression else Compression.STORED, encrypted, filter).apply {
                versionValid = options and 1L != 0L
                this.fileVersion = fileVersion
                this.filetime = filetime
            }
        }

        // Reading.

        private fun u8(): Int = input.read().also { if (it < 0) throw EOFException("The setup data ends early") }
        private fun little(count: Int): ByteBuffer = ByteBuffer.wrap(InnoSetupInstaller.readFully(input, count)).order(ByteOrder.LITTLE_ENDIAN)
        private fun u16() = little(2).getShort().toInt() and 0xFFFF
        private fun i16() = little(2).getShort().toInt()
        private fun u32() = little(4).getInt().toLong() and 0xFFFFFFFFL
        private fun i32() = little(4).getInt()
        private fun u64() = little(8).getLong()
        private fun i64() = little(8).getLong()
        private fun bytes(count: Int) = InnoSetupInstaller.readFully(input, count)
        private fun count(): Int = u32().let { if (it > Int.MAX_VALUE) throw IOException("Bad entry count $it") else it.toInt() }

        /** A length and that many bytes, read in pieces: a length read from the wrong place ends the data rather than the memory. */
        private fun binary(): ByteArray {
            var left = u32()
            val out = ByteArrayOutputStream(minOf(left, 1L shl 16).toInt())
            val buffer = ByteArray(10 * 1024)
            while (left > 0) {
                val read = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (read < 0) throw EOFException("The setup data ends early")
                out.write(buffer, 0, read)
                left -= read
            }
            return out.toByteArray()
        }

        private fun decode(bytes: ByteArray) = String(bytes, charset)
        private fun text() = decode(binary())
        /** A windows_version_range: the begin and end versions, each Windows 9x and NT (10 bytes). */
        private fun winver() = bytes(20)

        private fun enumeration(count: Int): Int = u8().also { if (it >= count) warnings++ }

        /** Flags kept as set bits: a byte per eight, three bytes padded to four; a bit past [count] warns. */
        private fun flags(count: Int): Long {
            val bits = flagReader(count)
            if (bits ushr count != 0L) warnings++
            return bits
        }

        private fun flagReader(count: Int): Long {
            val size = (count + 7) / 8
            var bits = 0L
            for (index in 0 until size) bits = bits or (u8().toLong() shl (8 * index))
            if (size == 3) u8()
            return bits
        }

        /** A header block: its CRC-checked size and compression, then 4 KiB pieces, each after its CRC. */
        private fun block(program: FileChannel, position: Long): Pair<InputStream, Long> {
            val head = ByteBuffer.wrap(InnoSetupInstaller.readFully(program, position, 9)).order(ByteOrder.LITTLE_ENDIAN)
            val expected = head.getInt().toLong() and 0xFFFFFFFFL
            val stored = head.getInt().toLong() and 0xFFFFFFFFL
            val compressed = head.get().toInt() != 0
            val crc = CRC32().apply { update(head.array(), 4, 5) }
            if (crc.value != expected) throw IOException("Header block CRC32 mismatch")
            val pieces = BlockPieces(program, position + 9, stored)
            return (if (compressed) InnoSetupInstaller.lzma1(pieces, null) else pieces) to position + 9 + stored
        }

        /** [input] is at its end: reading on ends it, or runs out of the compressed data it reads. */
        private fun requireEnd(input: InputStream, what: String) {
            val more = try { input.read() >= 0 } catch (_: EOFException) { false }
            if (more) throw IOException(what)
        }

        private fun charset(codepage: Int): Charset = when (codepage) {
            65001 -> Charsets.UTF_8
            1200 -> Charsets.UTF_16LE
            20127 -> Charsets.US_ASCII
            28591 -> Charsets.ISO_8859_1
            437, 850, 852, 855, 857, 860, 861, 862, 863, 865, 866, 869 -> Charset.forName("IBM$codepage")
            874 -> Charset.forName("x-windows-874")
            932 -> Charset.forName("windows-31j")
            936 -> Charset.forName("GBK")
            949 -> Charset.forName("x-windows-949")
            950 -> Charset.forName("x-windows-950")
            else -> Charset.forName("windows-$codepage")
        }
    }

    /** A header block's pieces as one stream: 4 KiB at most each, each checked against the CRC32 before it. */
    private class BlockPieces(private val program: FileChannel, private var position: Long, private var left: Long) : InputStream() {
        private var piece = ByteArray(0)
        private var at = 0

        private fun fill(): Boolean {
            if (at < piece.size) return true
            if (left <= 0) return false
            if (left < 5) throw IOException("Header block ends inside a piece")
            val crc = ByteBuffer.wrap(InnoSetupInstaller.readFully(program, position, 4)).order(ByteOrder.LITTLE_ENDIAN)
                .getInt().toLong() and 0xFFFFFFFFL
            val size = minOf(4096L, left - 4).toInt()
            piece = InnoSetupInstaller.readFully(program, position + 4, size)
            at = 0
            position += 4 + size
            left -= 4 + size
            if (CRC32().apply { update(piece) }.value != crc) throw IOException("Header block piece CRC32 mismatch")
            return true
        }

        override fun read(): Int = if (fill()) piece[at++].toInt() and 0xFF else -1

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (!fill()) return -1
            val count = minOf(length, piece.size - at)
            System.arraycopy(piece, at, buffer, offset, count)
            at += count
            return count
        }
    }
}

/** File entry options by name, one numbering for every 5.x layout. */
internal object FileOption {
    private val NAMES = FILE_FLAGS_BASE + listOf("UninsNoSharedFilePrompt", "CreateAllSubDirs", "Bits32", "Bits64",
        "ExternalSizePreset", "SetNtfsCompression", "UnsetNtfsCompression", "GacInstall")
    fun bit(name: String): Long = 1L shl NAMES.indexOf(name).also { require(it >= 0) { name } }
    val DELETE_AFTER_INSTALL = bit("DeleteAfterInstall")
    val COMPARE_TIME_STAMP = bit("CompareTimeStamp")
    val OVERWRITE_SAME_VERSION = bit("OverwriteSameVersion")
    val IGNORE_VERSION = bit("IgnoreVersion")
    val PROMPT_IF_OLDER = bit("PromptIfOlder")
    val REPLACE_SAME_VERSION_IF_CONTENTS_DIFFER = bit("ReplaceSameVersionIfContentsDiffer")
    val BITS32 = bit("Bits32")
    val BITS64 = bit("Bits64")
}

/** The file options every layout from 5.0.0 has, in their stored order. */
internal val FILE_FLAGS_BASE = listOf("ConfirmOverwrite", "NeverUninstall", "RestartReplace", "DeleteAfterInstall",
    "RegisterServer", "RegisterTypeLib", "SharedFile", "CompareTimeStamp", "FontIsNotTrueType", "SkipIfSourceDoesntExist",
    "OverwriteReadOnly", "OverwriteSameVersion", "CustomDestName", "OnlyIfDestFileExists", "NoRegError",
    "UninsRestartDelete", "OnlyIfDoesntExist", "IgnoreVersion", "PromptIfOlder", "DontCopy", "UninsRemoveReadOnly",
    "RecurseSubDirsExternal", "ReplaceSameVersionIfContentsDiffer", "DontVerifyChecksum")
