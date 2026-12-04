// SPDX-License-Identifier: GPL-2.0-or-later
package com.mrjackspade.kairo.frontend

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.LZMA2InputStream
import org.tukaani.xz.LZMAInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.InflaterInputStream

/**
 * An Inno Setup installer (GOG's offline installers are Inno Setup), read without running it: its
 * setup program's loader table, its compressed headers, and the files it installs into the
 * program's folder (`{app}`), from the program itself or from its `-1.bin`, `-2.bin`… slices.
 * Every file is checked as it is read: its size and the checksum the installer stores for it.
 *
 * Ported from innoextract (1.9 and its later 6.3/6.4 support), Copyright (C) 2011-2020 Daniel
 * Scharrer, under the zlib license (FRONTEND_NOTICES.txt). Altered: rewritten in Kotlin; reads Inno
 * Setup 5.0.0 to 6.4.x; reads
 * only what installing the program's folder needs; a checksum or size mismatch fails.
 */
class InnoSetupInstaller private constructor(
    private val slices: Slices,
    /** The header's version line, such as `Inno Setup Setup Data (5.5.7) (u)`. */
    val version: String,
    /** The languages the installer offers, by name. */
    val languages: List<String>,
    /** The files it installs into the program's folder, by path from it, in the order it stores them. */
    val members: List<Member>,
    /** The folders it makes there, empty ones too, by path from it. */
    val directories: List<String>,
    /** The shortcuts it makes to files in the program's folder, in the order it makes them. */
    val shortcuts: List<Shortcut>,
    /** The program's name as the installer gives it ([title]). */
    val title: String?
) : Closeable {
    /** A file: its [name] (path from the program's folder, `/` between folders) and [size]. */
    class Member internal constructor(val name: String, val size: Long,
                                      internal val locations: List<DataEntry>, internal val checksum: Checksum?) {
        /** The same file installed at [name]. */
        internal fun renamed(name: String) = Member(name, size, locations, checksum)
    }

    /**
     * A shortcut: its [name], the file it starts ([target], from the program's folder), its
     * [arguments] (the program's folder in them as a path from [folder]), and the folder it starts in
     * ([folder], from the program's folder; null for the target's own).
     */
    data class Shortcut(val name: String, val target: String, val arguments: String, val folder: String?)

    /** This installer's files and folders as [members] and [directories]: what its install leaves (GogScript). */
    internal fun with(members: List<Member>, directories: List<String>) =
        InnoSetupInstaller(slices, version, languages, members, directories, shortcuts, title)

    /** One file of the installer: the program or a slice. */
    class Part(val channel: FileChannel, val closeable: Closeable)

    /** A slice the files need is missing: none of [names] is there. */
    class MissingPart(val names: List<String>) : IOException("The installer's part ${names.first()} is missing")

    /** The installer's files, named by its file list: every file's path, size and checksums, and its folders. */
    fun contentDigest(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeUTF(version)
            for (member in members) {
                out.writeUTF(member.name)
                out.writeLong(member.size)
                out.writeUTF(member.checksum?.let { it.algorithm + ":" + it.value.hex() } ?: "")
                out.writeInt(member.locations.size)
                for (location in member.locations) {
                    out.writeLong(location.fileSize)
                    out.writeUTF(location.checksum.algorithm + ":" + location.checksum.value.hex())
                }
            }
            directories.forEach { out.writeUTF(it) }
        }
        return MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray())
    }

    /** [member]'s content, from its chunk's start; it fails at its end if its size or a checksum is not the installer's. */
    fun open(member: Member): InputStream = MemberStream(member, ChunkCursor(), true)

    /**
     * Every file in the order the installer stores them, each handed to [visit] with its content,
     * which reads on from the previous file's place in a shared chunk. What [visit] leaves unread
     * is read and checked after it returns.
     */
    fun read(visit: (Member, InputStream) -> Unit) {
        val cursor = ChunkCursor()
        try {
            for (member in members.sortedWith(compareBy({ it.locations[0].firstSlice }, { it.locations[0].chunkOffset },
                    { it.locations[0].fileOffset }))) {
                val input = MemberStream(member, cursor, false)
                visit(member, input)
                input.drain()
            }
        } finally { cursor.close() }
    }

    override fun close() = slices.close()

    internal class Checksum(val algorithm: String, val value: ByteArray)

    /** Where a file's data is: a chunk ([firstSlice], [chunkOffset]) and its place in the chunk's decompressed bytes. */
    internal class DataEntry(val firstSlice: Int, val chunkOffset: Long, val chunkSize: Long, val fileOffset: Long,
                             val fileSize: Long, val checksum: Checksum, val compression: Compression,
                             val encrypted: Boolean, val filter: Filter) {
        /** The size once read; a GOG Galaxy part is deflated and inflates to its own size. */
        var uncompressedSize: Long = fileSize
        var inflate = false
        /** Its version resource, when it has a valid one, and its time: what decides between files installed to one path. */
        var versionValid = false
        var fileVersion = 0L
        var filetime = 0L
    }

    internal enum class Compression { STORED, ZLIB, BZIP2, LZMA1, LZMA2, UNKNOWN }
    internal enum class Filter { NONE, CALL_4108, CALL_5200, CALL_5309 }

    /** The decompressed bytes of the chunk read last, so files that follow each other in it are read in one pass. */
    private inner class ChunkCursor : Closeable {
        private var key: Pair<Int, Long>? = null
        private var input: InputStream? = null
        private var position = 0L

        /** The chunk of [entry], at [DataEntry.fileOffset]. */
        fun at(entry: DataEntry): InputStream {
            if (key != (entry.firstSlice to entry.chunkOffset) || position > entry.fileOffset) {
                input?.close()
                input = chunk(entry)
                key = entry.firstSlice to entry.chunkOffset
                position = 0
            }
            val chunk = input!!
            skipFully(chunk, entry.fileOffset - position)
            position = entry.fileOffset + entry.fileSize
            return chunk
        }

        override fun close() { input?.close(); input = null; key = null }
    }

    /** The decompressed bytes of [entry]'s chunk, from its start. */
    private fun chunk(entry: DataEntry): InputStream {
        if (entry.encrypted) throw IOException("The installer's files are encrypted with a password")
        val raw = slices.stream(entry.firstSlice, entry.chunkOffset)
        val magic = readFully(raw, 4)
        if (!magic.contentEquals(CHUNK_MAGIC)) throw IOException("Bad chunk at slice ${entry.firstSlice} offset ${entry.chunkOffset}")
        val bounded = Bounded(raw, entry.chunkSize, "chunk")
        return when (entry.compression) {
            Compression.STORED -> bounded
            Compression.ZLIB -> InflaterInputStream(bounded)
            Compression.BZIP2 -> BZip2CompressorInputStream(bounded)
            Compression.LZMA1 -> lzma1(bounded, chunkNeed(entry))
            Compression.LZMA2 -> {
                val prop = bounded.read()
                if (prop < 0 || prop > 40) throw IOException("Bad LZMA2 chunk property $prop")
                val dictionary = if (prop == 40) 0xFFFFFFFFL else (2L or (prop.toLong() and 1)) shl (prop / 2 + 11)
                LZMA2InputStream(bounded, window(dictionary, chunkNeed(entry)))
            }
            Compression.UNKNOWN -> throw IOException("Unknown chunk compression")
        }
    }

    /** How much of [entry]'s chunk its files use: the window a decoder needs is never more. */
    private fun chunkNeed(entry: DataEntry): Long = members.asSequence().flatMap { it.locations.asSequence() }
        .filter { it.firstSlice == entry.firstSlice && it.chunkOffset == entry.chunkOffset }
        .maxOf { it.fileOffset + it.fileSize }

    /**
     * A member's content: its data entries in order, each limited to its size, decoded (call
     * instructions), checked against its checksum, and inflated when it is a GOG Galaxy part; then
     * checked as a whole. [own] streams close their chunk with themselves.
     */
    private inner class MemberStream(private val member: Member, private val cursor: ChunkCursor,
                                     private val own: Boolean) : InputStream() {
        private var index = 0
        private var current: Location? = null
        private var total = 0L
        private val digest = member.checksum?.let { MessageDigest.getInstance(it.algorithm) }
        private var done = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            while (true) {
                if (done) return -1
                val location = current ?: if (index < member.locations.size) {
                    Location(cursor.at(member.locations[index]), member.locations[index], member.name).also { current = it; index++ }
                } else { finish(); return -1 }
                val read = location.read(buffer, offset, length)
                if (read < 0) { current = null; continue }
                digest?.update(buffer, offset, read)
                total += read
                return read
            }
        }

        private fun finish() {
            done = true
            if (total != member.size) throw IOException("${member.name}: ${total} bytes, not ${member.size}")
            if (digest != null && !digest.digest().contentEquals(member.checksum!!.value))
                throw IOException("${member.name} does not match its ${member.checksum.algorithm} checksum")
        }

        fun drain() {
            val buffer = ByteArray(1 shl 16)
            while (read(buffer, 0, buffer.size) >= 0) Unit
        }

        override fun close() { if (own) cursor.close() }
    }

    /** One data entry of a member, read from its chunk at its place. */
    private class Location(chunk: InputStream, private val entry: DataEntry, private val name: String) : InputStream() {
        private val checked = Digested(filtered(Bounded(chunk, entry.fileSize, name), entry.filter), entry.checksum, name)
        private val output: InputStream = if (entry.inflate) InflaterInputStream(checked) else checked
        private var count = 0L

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = output.read(buffer, offset, length)
            if (read < 0) {
                // A deflated part's stream ends before its bytes do only if they are not the installer's.
                val rest = ByteArray(1 shl 12)
                while (checked.read(rest, 0, rest.size) >= 0) Unit
                if (count != entry.uncompressedSize) throw IOException("$name: $count bytes, not ${entry.uncompressedSize}")
                return -1
            }
            count += read
            return read
        }

        private fun filtered(input: InputStream, filter: Filter): InputStream = when (filter) {
            Filter.NONE -> input
            Filter.CALL_4108 -> CallFilter4108(input)
            Filter.CALL_5200 -> CallFilter5200(input, false)
            Filter.CALL_5309 -> CallFilter5200(input, true)
        }
    }

    /** [input]'s next [size] bytes; ending sooner fails. */
    private class Bounded(private val input: InputStream, size: Long, private val name: String) : InputStream() {
        private var left = size
        override fun read(): Int {
            if (left <= 0) return -1
            val value = input.read()
            if (value < 0) throw EOFException("$name ends early")
            left--
            return value
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (left <= 0) return -1
            if (length == 0) return 0
            val read = input.read(buffer, offset, minOf(length.toLong(), left).toInt())
            if (read < 0) throw EOFException("$name ends early")
            left -= read
            return read
        }
    }

    /** [input], checked against [checksum] at its end. */
    private class Digested(private val input: InputStream, private val checksum: Checksum, private val name: String) : InputStream() {
        private val crc = if (checksum.algorithm == "CRC32") CRC32() else null
        private val digest = if (crc == null) MessageDigest.getInstance(checksum.algorithm) else null
        private var checked = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = input.read(buffer, offset, length)
            if (read < 0) {
                if (!checked) {
                    checked = true
                    val actual = crc?.value?.let { ByteBuffer.allocate(4).putInt(it.toInt()).array() } ?: digest!!.digest()
                    if (!actual.contentEquals(checksum.value)) throw IOException("$name does not match its ${checksum.algorithm} checksum")
                }
                return -1
            }
            crc?.update(buffer, offset, read)
            digest?.update(buffer, offset, read)
            return read
        }
    }

    /** Inno Setup 4.1.8 to 5.1.x's call instruction filter, undone. */
    private class CallFilter4108(private val input: InputStream) : InputStream() {
        private var address = 0L
        private var addressBytesLeft = 0
        private var addressOffset = 5L

        override fun read(): Int {
            val value = input.read()
            if (value < 0) return -1
            var byte = value
            if (addressBytesLeft == 0) {
                if (byte == 0xE8 || byte == 0xE9) {
                    address = (-addressOffset) and 0xFFFFFFFFL
                    addressBytesLeft = 4
                }
            } else {
                address = (address + byte) and 0xFFFFFFFFL
                byte = (address and 0xFF).toInt()
                address = address ushr 8
                addressBytesLeft--
            }
            addressOffset = (addressOffset + 1) and 0xFFFFFFFFL
            return byte
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            var count = 0
            while (count < length) {
                val value = read()
                if (value < 0) return if (count == 0) -1 else count
                buffer[offset + count++] = value.toByte()
            }
            return count
        }
    }

    /** Inno Setup 5.2.0's call instruction filter, undone; [flip] is 5.3.9's, which also flips the high byte. */
    private class CallFilter5200(private val input: InputStream, private val flip: Boolean) : InputStream() {
        private var offset = 0L
        private val pending = ByteArray(4)
        private var pendingAt = 0
        private var pendingCount = 0

        override fun read(): Int {
            if (pendingAt < pendingCount) return pending[pendingAt++].toInt() and 0xFF
            val byte = input.read()
            if (byte < 0) return -1
            offset++
            if (byte != 0xE8 && byte != 0xE9) return byte
            val blockLeft = BLOCK - ((offset - 1) % BLOCK)
            if (blockLeft < 5) return byte
            var got = 0
            while (got < 4) {
                val next = input.read()
                if (next < 0) break
                pending[got++] = next.toByte()
            }
            offset += got
            pendingAt = 0
            pendingCount = got
            if (got == 4) {
                val high = pending[3].toInt() and 0xFF
                if (high == 0x00 || high == 0xFF) {
                    val address = offset and 0xFFFFFF
                    val stored = (pending[0].toLong() and 0xFF) or ((pending[1].toLong() and 0xFF) shl 8) or
                        ((pending[2].toLong() and 0xFF) shl 16)
                    val relative = (stored - address) and 0xFFFFFFFFL
                    pending[0] = relative.toByte()
                    pending[1] = (relative shr 8).toByte()
                    pending[2] = (relative shr 16).toByte()
                    if (flip && relative and 0x800000L != 0L) pending[3] = high.inv().toByte()
                }
            }
            return byte
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            var count = 0
            while (count < length) {
                val value = read()
                if (value < 0) return if (count == 0) -1 else count
                buffer[offset + count++] = value.toByte()
            }
            return count
        }

        private companion object { const val BLOCK = 0x10000L }
    }

    /** The program and its slices, read as innoextract's slice reader reads them. */
    private class Slices(private val program: Part, private val dataOffset: Long, private val names: (Int) -> List<String>,
                         private val find: (String) -> Part?) : Closeable {
        private class Slice(val part: Part, val size: Long)
        private val opened = HashMap<Int, Slice>()

        private fun slice(index: Int): Slice = opened.getOrPut(index) {
            if (dataOffset != 0L) {
                if (index != 0) throw IOException("A single-file installer has no slice $index")
                Slice(program, minOf(program.channel.size(), Int.MAX_VALUE.toLong()))
            } else {
                val candidates = names(index)
                val part = candidates.firstNotNullOfOrNull(find) ?: throw MissingPart(candidates)
                val head = ByteBuffer.wrap(readFully(part.channel, 0, 12)).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                val magic = ByteArray(8).also { head.get(it) }
                if (!SLICE_MAGICS.any { it.contentEquals(magic) }) throw IOException("${candidates.first()} is not a slice of this installer")
                val size = head.getInt().toLong() and 0xFFFFFFFFL
                if (size > part.channel.size() || size < 12) throw IOException("${candidates.first()} has a bad size")
                Slice(part, size)
            }
        }

        /** The bytes from [offset] in slice [index], read on into the slices after it. */
        fun stream(index: Int, offset: Long): InputStream = object : InputStream() {
            var slice = index
            var position = offset + dataOffset

            init { if (position > slice(slice).size) throw IOException("Slice $slice has no offset $offset") }

            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
            }

            override fun read(buffer: ByteArray, at: Int, length: Int): Int {
                if (length == 0) return 0
                var current = slice(slice)
                if (position >= current.size) {
                    slice++
                    current = slice(slice)
                    position = 12
                }
                val count = minOf(length.toLong(), current.size - position).toInt()
                val target = ByteBuffer.wrap(buffer, at, count)
                while (target.hasRemaining()) {
                    val read = current.part.channel.read(target, position + target.position() - at)
                    if (read < 0) throw EOFException("Slice $slice ends early")
                }
                position += count
                return count
            }
        }

        override fun close() {
            var failure: Throwable? = null
            (listOf(program) + opened.values.map { it.part }.filter { it !== program }).forEach { part ->
                try { part.closeable.close() } catch (error: Throwable) {
                    if (failure == null) failure = error else failure!!.addSuppressed(error)
                }
            }
            failure?.let { throw it }
        }
    }

    companion object {
        private val CHUNK_MAGIC = byteArrayOf('z'.code.toByte(), 'l'.code.toByte(), 'b'.code.toByte(), 0x1A)
        private val SLICE_MAGICS = listOf("idska16", "idska32").map { (it.toByteArray(Charsets.US_ASCII) + 0x1A).copyOf(8) }

        /** The loader table's magics and the loader versions they mark. */
        private val LOADER_MAGICS: List<Pair<ByteArray, Int>> = listOf(
            bytes("rDlPtS02", 0x87, 'e', 'V', 'x') to v(1, 2, 10), bytes("rDlPtS04", 0x87, 'e', 'V', 'x') to v(4, 0, 0),
            bytes("rDlPtS05", 0x87, 'e', 'V', 'x') to v(4, 0, 3), bytes("rDlPtS06", 0x87, 'e', 'V', 'x') to v(4, 0, 10),
            bytes("rDlPtS07", 0x87, 'e', 'V', 'x') to v(4, 1, 6),
            bytes("rDlPtS", 0xCD, 0xE6, 0xD7, '{', 0x0B, '*') to v(5, 1, 5),
            bytes("nS5W7dT", 0x83, 0xAA, 0x1B, 0x0F, 'j') to v(5, 1, 5))

        /** The setup data versions read (innoextract's from 5.0.0 on), by the header's version line. */
        private class Known(val name: String, val value: Int, val unicode: Boolean)
        private val KNOWN: List<Known> = listOf(
            Known("Inno Setup Setup Data (5.0.0)", v(5, 0, 0), false), Known("Inno Setup Setup Data (5.0.1)", v(5, 0, 1), false),
            Known("Inno Setup Setup Data (5.0.3)", v(5, 0, 3), false), Known("Inno Setup Setup Data (5.0.4)", v(5, 0, 4), false),
            Known("Inno Setup Setup Data (5.1.0)", v(5, 1, 0), false), Known("Inno Setup Setup Data (5.1.2)", v(5, 1, 2), false),
            Known("Inno Setup Setup Data (5.1.7)", v(5, 1, 7), false), Known("Inno Setup Setup Data (5.1.10)", v(5, 1, 10), false),
            Known("Inno Setup Setup Data (5.1.13)", v(5, 1, 13), false), Known("Inno Setup Setup Data (5.2.0)", v(5, 2, 0), false),
            Known("Inno Setup Setup Data (5.2.1)", v(5, 2, 1), false), Known("Inno Setup Setup Data (5.2.3)", v(5, 2, 3), false),
            Known("Inno Setup Setup Data (5.2.5)", v(5, 2, 5), false), Known("Inno Setup Setup Data (5.2.5) (u)", v(5, 2, 5), true),
            Known("Inno Setup Setup Data (5.3.0)", v(5, 3, 0), false), Known("Inno Setup Setup Data (5.3.0) (u)", v(5, 3, 0), true),
            Known("Inno Setup Setup Data (5.3.3)", v(5, 3, 3), false), Known("Inno Setup Setup Data (5.3.3) (u)", v(5, 3, 3), true),
            Known("Inno Setup Setup Data (5.3.5)", v(5, 3, 5), false), Known("Inno Setup Setup Data (5.3.5) (u)", v(5, 3, 5), true),
            Known("Inno Setup Setup Data (5.3.6)", v(5, 3, 6), false), Known("Inno Setup Setup Data (5.3.6) (u)", v(5, 3, 6), true),
            Known("Inno Setup Setup Data (5.3.7)", v(5, 3, 7), false), Known("Inno Setup Setup Data (5.3.7) (u)", v(5, 3, 7), true),
            Known("Inno Setup Setup Data (5.3.8)", v(5, 3, 8), false), Known("Inno Setup Setup Data (5.3.8) (u)", v(5, 3, 8), true),
            Known("Inno Setup Setup Data (5.3.9)", v(5, 3, 9), false), Known("Inno Setup Setup Data (5.3.9) (u)", v(5, 3, 9), true),
            Known("Inno Setup Setup Data (5.3.10)", v(5, 3, 10), false), Known("Inno Setup Setup Data (5.3.10) (u)", v(5, 3, 10), true),
            Known("", v(5, 3, 10, 1), false), Known("", v(5, 3, 10, 1), true),
            Known("Inno Setup Setup Data (5.4.2)", v(5, 4, 2), false), Known("Inno Setup Setup Data (5.4.2) (u)", v(5, 4, 2), true),
            Known("", v(5, 4, 2, 1), false), Known("", v(5, 4, 2, 1), true),
            Known("Inno Setup Setup Data (5.5.0)", v(5, 5, 0), false), Known("Inno Setup Setup Data (5.5.0) (u)", v(5, 5, 0), true),
            Known("", v(5, 5, 0, 1), false), Known("", v(5, 5, 0, 1), true),
            Known("Inno Setup Setup Data (5.5.6)", v(5, 5, 6), false), Known("Inno Setup Setup Data (5.5.6) (u)", v(5, 5, 6), true),
            Known("Inno Setup Setup Data (5.5.7)", v(5, 5, 7), false), Known("Inno Setup Setup Data (5.5.7) (u)", v(5, 5, 7), true),
            Known("Inno Setup Setup Data (5.5.7) (U)", v(5, 5, 7), true), Known("Inno Setup Setup Data (5.5.8) (u)", v(5, 5, 7), true),
            Known("", v(5, 5, 7, 1), false), Known("", v(5, 5, 7, 1), true),
            Known("Inno Setup Setup Data (5.6.0)", v(5, 6, 0), false), Known("Inno Setup Setup Data (5.6.0) (u)", v(5, 6, 0), true),
            Known("Inno Setup Setup Data (5.6.2)", v(5, 6, 2), false), Known("Inno Setup Setup Data (5.6.2) (u)", v(5, 6, 2), true),
            Known("Inno Setup Setup Data (6.0.0) (u)", v(6, 0, 0), true), Known("Inno Setup Setup Data (6.1.0) (u)", v(6, 1, 0), true),
            // From 6.3.0 every installer is Unicode, and its version line no longer says so.
            Known("Inno Setup Setup Data (6.3.0)", v(6, 3, 0), true), Known("Inno Setup Setup Data (6.4.0)", v(6, 4, 0), true),
            Known("Inno Setup Setup Data (6.4.0.1)", v(6, 4, 0, 1), true))

        private fun v(a: Int, b: Int, c: Int, d: Int = 0) = (a shl 24) or (b shl 16) or (c shl 8) or d

        private fun bytes(vararg parts: Any): ByteArray = ByteArrayOutputStream().apply {
            for (part in parts) when (part) {
                is String -> write(part.toByteArray(Charsets.US_ASCII))
                is Char -> write(part.code)
                is Int -> write(part)
            }
        }.toByteArray()

        /** A slice's file name: `<base>-<n>.bin`, or `<base>-<n><letter>.bin` with several slices on a disk. */
        fun sliceName(base: String, slice: Int, slicesPerDisk: Int): String {
            require(slicesPerDisk > 0) { "Slices per disk must not be zero" }
            return if (slicesPerDisk == 1) "$base-${slice + 1}.bin"
                else "$base-${slice / slicesPerDisk + 1}${'a' + slice % slicesPerDisk}.bin"
        }

        /** Whether [program] is an Inno Setup installer: its loader table is there, intact, and names setup data. */
        fun isInstaller(program: FileChannel): Boolean {
            val table = loaderTable(program) ?: return false
            if (table.headerOffset + 64 > program.size()) return false
            return String(readFully(program, table.headerOffset, 64), Charsets.ISO_8859_1).startsWith("Inno Setup Setup Data (")
        }

        /** What an installer's setup data says, read from its headers: what it installs is not read. */
        class Listing internal constructor(
            /** Whether GOG made it (its publisher or a URL is GOG's), so GOG's install steps apply. */
            val gog: Boolean,
            /** The paths it installs into the program's folder, every language's, before GOG's script runs. */
            val names: List<String>,
            /** The shortcuts it makes to files in the program's folder, every language's. */
            val shortcuts: List<Shortcut>
        )

        /** [program]'s [Listing] (its file name [programName]); fails as [open] does. */
        fun listing(program: FileChannel, programName: String): Listing {
            val loaded = setup(program, programName)
            val selected = Selection.select(loaded.info, null)
            return Listing(loaded.gog, selected.members.map { it.name }, selected.shortcuts)
        }

        /**
         * An installer's loader [table], its setup data ([info]) and version [line]. A GOG setup's
         * data is read as GOG Galaxy's scripts give it ([Galaxy]): its files, parts and languages are
         * those its script names, so the languages offered are the ones its files are installed for.
         */
        private class Loaded(val table: LoaderTable, val info: Setup, val line: String, val gog: Boolean)

        private fun setup(program: FileChannel, programName: String): Loaded {
            val table = loaderTable(program) ?: throw IOException("$programName is not an Inno Setup installer")
            val line = String(readFully(program, table.headerOffset, 64), Charsets.ISO_8859_1).substringBefore('\u0000')
            val listed = KNOWN.firstOrNull { it.name.isNotEmpty() && it.name == line }
                ?: throw IOException("$programName's setup data, $line, is not a version this reads")
            val info = Setup.load(program, table.headerOffset + 64, listed.value, listed.unicode, line)
            val gog = Galaxy.isGog(info)
            if (gog) Galaxy.apply(info)
            return Loaded(table, info, line, gog)
        }

        /**
         * Opens the installer whose program is [program] (its file name [programName]); [find] gives
         * a slice by file name, or null when it is not there. [language] picks, from the languages it
         * offers, the one whose files it installs; null installs the files of every language.
         * Setup data older than 5.0.0, or newer than 6.4.x, fails naming its version.
         */
        fun open(program: Part, programName: String, find: (String) -> Part?,
                 language: (List<String>) -> String? = { null }): InnoSetupInstaller {
            var slices: Slices? = null
            try {
                val loaded = setup(program.channel, programName)
                val info = loaded.info
                val stem = programName.substringBeforeLast('.')
                val base2 = info.baseFilename.replace('/', '_').replace('\\', '_')
                slices = Slices(program, loaded.table.dataOffset, { slice ->
                    listOf(sliceName(stem, slice, info.slicesPerDisk), sliceName(base2, slice, info.slicesPerDisk)).distinct()
                }, find)
                val chosen = language(info.languageNames)
                require(chosen == null || chosen in info.languageNames) { "$chosen is not one of the installer's languages" }
                val selection = Selection.select(info, chosen)
                val installer = InnoSetupInstaller(slices, loaded.line, info.languageNames, selection.members,
                    selection.directories, selection.shortcuts, title(info.appName, info.defaultDirName))
                return if (loaded.gog) GogScript.apply(installer, chosen) else installer
            } catch (failure: Throwable) {
                val closing: Closeable = slices ?: program.closeable
                runCatching { closing.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }

        /**
         * The program's name from its installer's [appName] (AppName), else the last folder of the
         * folder it installs to by default ([defaultDirName], DefaultDirName: `{sd}\GOG Games\Darklands`);
         * null when neither gives one. A name holding a constant (`{cm:AppName}`) is known only as
         * Setup runs, so it gives none; `{{` is a brace.
         */
        internal fun title(appName: String, defaultDirName: String): String? {
            fun literal(text: String) = text.trim().takeIf { it.isNotEmpty() && '{' !in it.replace("{{", "") }
                ?.replace("{{", "{")
            return literal(appName) ?: literal(defaultDirName.trimEnd('\\', '/').substringAfterLast('\\').substringAfterLast('/'))
        }

        private class LoaderTable(val headerOffset: Long, val dataOffset: Long)

        /** The loader table: pointed to at 0x30 (before 5.1.5) or in the program's resource 11111 (since). */
        private fun loaderTable(program: FileChannel): LoaderTable? {
            if (program.size() >= 0x3C) {
                val head = ByteBuffer.wrap(readFully(program, 0x30, 12)).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                if (head.getInt() == 0x6F6E6E49) {
                    val offset = head.getInt().toLong() and 0xFFFFFFFFL
                    val complement = head.getInt().toLong() and 0xFFFFFFFFL
                    if (offset == complement.inv() and 0xFFFFFFFFL) return tableAt(program, offset)
                }
            }
            val resource = PeResources.find(program, 11111, 10) ?: return null
            return tableAt(program, resource)
        }

        private fun tableAt(program: FileChannel, position: Long): LoaderTable? {
            if (position + 12 + 4 * 9 > program.size()) return null
            val bytes = readFully(program, position, 12 + 4 * 9)
            val magic = bytes.copyOf(12)
            val version = LOADER_MAGICS.firstOrNull { it.first.contentEquals(magic) }?.second ?: return null
            val table = ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            table.position(12)
            fun u32() = table.getInt().toLong() and 0xFFFFFFFFL
            if (version >= v(5, 1, 5) && u32() != 1L) return null
            u32() // the loader's own size
            u32() // exe offset
            if (version < v(4, 1, 6)) u32() // exe compressed size
            u32() // exe uncompressed size
            u32() // exe checksum
            if (version < v(4, 0, 0)) u32() // message offset
            val headerOffset = u32()
            val dataOffset = u32()
            if (version >= v(4, 0, 10)) {
                val end = table.position()
                val expected = u32()
                val crc = CRC32().apply { update(bytes, 0, end) }
                if (crc.value != expected) return null
            }
            return LoaderTable(headerOffset, dataOffset)
        }

        internal fun readFully(channel: FileChannel, position: Long, count: Int): ByteArray {
            val buffer = ByteBuffer.allocate(count)
            while (buffer.hasRemaining()) {
                if (channel.read(buffer, position + buffer.position()) < 0) throw EOFException("The file ends early")
            }
            return buffer.array()
        }

        internal fun readFully(input: InputStream, count: Int): ByteArray {
            val bytes = ByteArray(count)
            var at = 0
            while (at < count) {
                val read = input.read(bytes, at, count - at)
                if (read < 0) throw EOFException("The installer's data ends early")
                at += read
            }
            return bytes
        }

        internal fun skipFully(input: InputStream, count: Long) {
            var left = count
            val buffer = ByteArray(1 shl 16)
            while (left > 0) {
                val read = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (read < 0) throw EOFException("The installer's data ends early")
                left -= read
            }
        }

        /** An LZMA1 stream's decoder: its properties byte and dictionary size, then the raw stream. */
        internal fun lzma1(input: InputStream, need: Long?): InputStream {
            val header = readFully(input, 5)
            val properties = header[0].toInt() and 0xFF
            if (properties > 9 * 5 * 5) throw IOException("Bad LZMA properties $properties")
            val dictionary = ByteBuffer.wrap(header, 1, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt().toLong() and 0xFFFFFFFFL
            return LZMAInputStream(input, -1, header[0], window(dictionary, need))
        }

        /** A decoder's window: the stream's dictionary, but no more than the bytes it will be asked for. */
        private fun window(dictionary: Long, need: Long?): Int {
            val bounded = if (need == null) dictionary else minOf(dictionary, maxOf(need, 4096L))
            return minOf(bounded, LZMAInputStream.DICT_SIZE_MAX.toLong()).toInt()
        }

        private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    }
}

/** A PE program's resources: the file offset of a resource's data, as innoextract's exe reader finds it. */
internal object PeResources {
    fun find(program: FileChannel, name: Int, type: Int): Long? {
        val size = program.size()
        if (size < 0x40) return null
        fun read(position: Long, count: Int): ByteBuffer? = if (position < 0 || position + count > size) null
            else ByteBuffer.wrap(InnoSetupInstaller.readFully(program, position, count)).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val dos = read(0, 2) ?: return null
        if (dos.getShort().toInt() and 0xFFFF != 0x5A4D) return null
        val newOffset = (read(0x3C, 2) ?: return null).getShort().toLong() and 0xFFFF
        val pe = read(newOffset, 4) ?: return null
        if (pe.getShort().toInt() and 0xFFFF != 0x4550 || pe.getShort().toInt() != 0) return null
        val coff = read(newOffset + 4, 20) ?: return null
        coff.position(2)
        val sectionCount = coff.getShort().toInt() and 0xFFFF
        coff.position(16)
        val optionalSize = coff.getShort().toInt() and 0xFFFF
        val optionalStart = newOffset + 24
        val magic = (read(optionalStart, 2) ?: return null).getShort().toInt() and 0xFFFF
        val countAt = optionalStart + 2 + if (magic == 0x20B) 106 else 90
        val directories = read(countAt, 4 + 8 * 3) ?: return null
        val directoryCount = directories.getInt().toLong() and 0xFFFFFFFFL
        if (directoryCount < 3) return null
        directories.position(4 + 16)
        val resourceAddress = directories.getInt().toLong() and 0xFFFFFFFFL
        val resourceSize = directories.getInt().toLong() and 0xFFFFFFFFL
        if (resourceAddress == 0L || resourceSize == 0L) return null
        val sectionTable = optionalStart + optionalSize
        val sections = (0 until sectionCount).map { index ->
            val section = read(sectionTable + index * 40L, 40) ?: return null
            section.position(8)
            val virtualSize = section.getInt().toLong() and 0xFFFFFFFFL
            val virtualAddress = section.getInt().toLong() and 0xFFFFFFFFL
            section.getInt()
            val rawAddress = section.getInt().toLong() and 0xFFFFFFFFL
            Triple(virtualSize, virtualAddress, rawAddress)
        }
        fun toFile(address: Long): Long = sections.firstOrNull { (virtualSize, virtualAddress, _) ->
            address >= virtualAddress && address < virtualAddress + virtualSize
        }?.let { (_, virtualAddress, rawAddress) -> address + rawAddress - virtualAddress } ?: 0L
        val root = toFile(resourceAddress)
        if (root == 0L) return null
        /** The entry of the table at [table] with [id] (or the first, for null): high bit set for a table. */
        fun entry(table: Long, id: Int?): Long? {
            val head = read(table + 12, 4) ?: return null
            val names = head.getShort().toInt() and 0xFFFF
            val ids = head.getShort().toInt() and 0xFFFF
            if (id == null) return (read(table + 16 + 4, 4) ?: return null).getInt().toLong() and 0xFFFFFFFFL
            val entries = read(table + 16 + names * 8L, ids * 8) ?: return null
            repeat(ids) {
                val entryId = entries.getInt().toLong() and 0xFFFFFFFFL
                val offset = entries.getInt().toLong() and 0xFFFFFFFFL
                if (entryId == id.toLong()) return offset
            }
            return 0L
        }
        val typeEntry = entry(root, type) ?: return null
        if (typeEntry and 0x80000000L == 0L) return null
        val nameEntry = entry(root + (typeEntry and 0x7FFFFFFFL), name) ?: return null
        if (nameEntry and 0x80000000L == 0L) return null
        val leaf = entry(root + (nameEntry and 0x7FFFFFFFL), null) ?: return null
        if (leaf == 0L || leaf and 0x80000000L != 0L) return null
        val data = read(root + leaf, 8) ?: return null
        val dataAddress = data.getInt().toLong() and 0xFFFFFFFFL
        val offset = toFile(dataAddress)
        return if (offset == 0L) null else offset
    }
}
