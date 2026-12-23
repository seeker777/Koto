package org.skepsun.kototoro.core.util

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import okio.FileHandle
import okio.FileMetadata
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.Sink
import okio.Source
import okio.buffer
import okio.openZip
import org.jetbrains.annotations.Blocking
import org.skepsun.kototoro.core.util.ext.toUnderlyingZipUri
import org.skepsun.kototoro.core.util.zip.ZipEntryNames
import org.skepsun.kototoro.core.util.zip.toZipEntryPath
import java.io.Closeable
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

/**
 * Random access to a ZIP archive behind a `content://` URI.
 *
 * SAF hands out a real file descriptor for documents on device storage, and a ZIP reader needs
 * nothing more than positional reads on it: neither a copy of the archive in the cache nor a
 * sequential scan up to the wanted entry. Both were O(volume size) per call, which for comic
 * volumes of a gigabyte or more made a SAF library fill the cache and stall the reader (#575).
 *
 * Providers that stream through a pipe cannot seek; [open] returns null for them and callers keep
 * their sequential fallback.
 */
class ContentZipArchive private constructor(
    private val descriptor: ParcelFileDescriptor,
    private val channel: FileChannel,
) : Closeable {

    /** The archive's entries rooted at `/`, readable until this archive is closed. */
    val fileSystem: FileSystem by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ChannelFileSystem().openZip(ARCHIVE_PATH)
    }

    /** The entry names the archive's author wrote; readers decode them as UTF-8 whatever the ZIP flag says (#682). */
    val entryNames: ZipEntryNames by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ZipEntryNames.read(channel)
    }

    override fun close() {
        runCatching { channel.close() }
        runCatching { descriptor.close() }
    }

    private val initialSizeBytes: Long = runCatching { channel.size() }.getOrDefault(-1L)

    /** True when the document changed size since open: it was rewritten under this archive. */
    internal fun hasChangedSize(): Boolean =
        runCatching { channel.size() }.getOrDefault(-1L) != initialSizeBytes

    private inner class ChannelFileSystem : FileSystem() {

        override fun openReadOnly(file: Path): FileHandle {
            if (file != ARCHIVE_PATH) throw FileNotFoundException("no such file: $file")
            return ChannelHandle()
        }

        override fun metadataOrNull(path: Path): FileMetadata? = if (path == ARCHIVE_PATH) {
            FileMetadata(isRegularFile = true, size = channel.size())
        } else {
            null
        }

        override fun canonicalize(path: Path): Path = path

        override fun list(dir: Path): List<Path> = throw IOException("not a directory: $dir")

        override fun listOrNull(dir: Path): List<Path>? = null

        override fun openReadWrite(file: Path, mustCreate: Boolean, mustExist: Boolean): FileHandle = readOnly()

        override fun source(file: Path): Source = openReadOnly(file).source()

        override fun sink(file: Path, mustCreate: Boolean): Sink = readOnly()

        override fun appendingSink(file: Path, mustExist: Boolean): Sink = readOnly()

        override fun createDirectory(dir: Path, mustCreate: Boolean) = readOnly()

        override fun atomicMove(source: Path, target: Path) = readOnly()

        override fun delete(path: Path, mustExist: Boolean) = readOnly()

        override fun createSymlink(source: Path, target: Path) = readOnly()

        private fun readOnly(): Nothing = throw IOException("read-only file system")
    }

    /** Positional reads only, so the handles of concurrent entry reads never move a shared cursor. */
    private inner class ChannelHandle : FileHandle(readWrite = false) {

        override fun protectedRead(fileOffset: Long, array: ByteArray, arrayOffset: Int, byteCount: Int): Int =
            channel.read(ByteBuffer.wrap(array, arrayOffset, byteCount), fileOffset)

        override fun protectedSize(): Long = channel.size()

        // The archive owns the descriptor; a handle is one of many views on it.
        override fun protectedClose() = Unit

        override fun protectedWrite(fileOffset: Long, array: ByteArray, arrayOffset: Int, byteCount: Int) =
            throw IOException("read-only")

        override fun protectedFlush() = throw IOException("read-only")

        override fun protectedResize(size: Long) = throw IOException("read-only")
    }

    companion object {

        private val ARCHIVE_PATH = "/archive".toPath()

        // Koto r46: reading a SAF CBZ opened the archive (provider IPC +
        // central-directory parse) for every page, several times per page.
        // Keep the last few archives open, refcounted so an archive is never
        // closed under a live entry stream, and drop one after a minute idle
        // or when the document changed size (rewritten under the same URI).
        private const val MAX_CACHED_ARCHIVES = 3
        private const val CACHED_ARCHIVE_IDLE_MS = 60_000L

        private class CachedArchive(val archive: ContentZipArchive) {
            var refs = 0
            var retired = false
            var lastUsedMs = SystemClock.elapsedRealtime()
        }

        private val cacheLock = Any()
        private val archiveCache = LinkedHashMap<String, CachedArchive>(16, 0.75f, true)

        @Blocking
        private fun acquireCached(resolver: ContentResolver, underlyingUri: Uri): CachedArchive? {
            val key = underlyingUri.toString()
            synchronized(cacheLock) {
                val now = SystemClock.elapsedRealtime()
                val iterator = archiveCache.entries.iterator()
                while (iterator.hasNext()) {
                    val cached = iterator.next().value
                    if (cached.refs == 0 && now - cached.lastUsedMs > CACHED_ARCHIVE_IDLE_MS) {
                        iterator.remove()
                        cached.archive.close()
                    }
                }
                archiveCache[key]?.let { cached ->
                    if (!cached.archive.hasChangedSize()) {
                        cached.refs++
                        cached.lastUsedMs = now
                        return cached
                    }
                    archiveCache.remove(key)
                    cached.retired = true
                    if (cached.refs == 0) cached.archive.close()
                }
            }
            val archive = open(resolver, underlyingUri) ?: return null
            try {
                // Parse the central directory now: a corrupt archive fails here,
                // exactly as when openEntry first touched fileSystem, and is
                // never cached.
                archive.fileSystem
            } catch (e: Throwable) {
                archive.close()
                throw e
            }
            val fresh = CachedArchive(archive)
            synchronized(cacheLock) {
                archiveCache[key]?.let { existing ->
                    if (!existing.archive.hasChangedSize()) {
                        existing.refs++
                        existing.lastUsedMs = SystemClock.elapsedRealtime()
                        archive.close()
                        return existing
                    }
                }
                fresh.refs = 1
                archiveCache[key] = fresh
                while (archiveCache.size > MAX_CACHED_ARCHIVES) {
                    val eldest = archiveCache.entries.firstOrNull { it.value.refs == 0 } ?: break
                    archiveCache.remove(eldest.key)
                    eldest.value.archive.close()
                }
                return fresh
            }
        }

        private fun releaseCached(cached: CachedArchive) {
            synchronized(cacheLock) {
                cached.refs--
                cached.lastUsedMs = SystemClock.elapsedRealtime()
                if (cached.refs == 0 && cached.retired) {
                    cached.archive.close()
                }
            }
        }

        /** Opens [uri] (a document, not a `zip+content` entry URI) for random access, or null when it cannot seek. */
        @Blocking
        fun open(resolver: ContentResolver, uri: Uri): ContentZipArchive? {
            val descriptor = try {
                resolver.openFileDescriptor(uri, "r")
            } catch (e: Exception) {
                // Providers without descriptor support throw a variety of exceptions; the fallback reports real errors.
                null
            } ?: return null
            val channel = FileInputStream(descriptor.fileDescriptor).channel
            val seekable = descriptor.statSize > 0 && runCatching { channel.position(0) }.isSuccess
            if (!seekable) {
                runCatching { channel.close() }
                runCatching { descriptor.close() }
                return null
            }
            return ContentZipArchive(descriptor, channel)
        }

        /** Opens [uri] only if it is seekable and begins with a 4-byte PK ZIP signature. */
        @Blocking
        fun openIfZip(resolver: ContentResolver, uri: Uri): ContentZipArchive? {
            val archive = open(resolver, uri) ?: return null
            val header = ByteArray(4)
            val isZip = runCatching {
                val read = archive.channel.read(ByteBuffer.wrap(header), 0L)
                org.skepsun.kototoro.local.data.hasZipMagicBytes(header, read)
            }.getOrDefault(false)
            if (!isZip) {
                archive.close()
                return null
            }
            return archive
        }

        /** Runs [block] with the stream of the entry a `zip+content` [uri] points at. */
        @Blocking
        inline fun <T> withEntry(resolver: ContentResolver, uri: Uri, block: (InputStream) -> T): T =
            openEntry(resolver, uri).use(block)

        /** The stream of the entry a `zip+content` [uri] points at; closing it releases the archive. */
        @Blocking
        fun openEntry(resolver: ContentResolver, uri: Uri): InputStream {
            val entryName = uri.fragment ?: throw IOException("ZIP URI has no entry name: $uri")
            acquireCached(resolver, uri.toUnderlyingZipUri())?.let { cached ->
                val stream = try {
                    synchronized(cached.archive) {
                        cached.archive.fileSystem.source(entryName.toZipEntryPath()).buffer().inputStream()
                    }
                } catch (e: Throwable) {
                    releaseCached(cached)
                    throw e
                }
                return object : FilterInputStream(stream) {
                    private val released = AtomicBoolean(false)

                    override fun close() {
                        try {
                            super.close()
                        } finally {
                            if (released.compareAndSet(false, true)) {
                                releaseCached(cached)
                            }
                        }
                    }
                }
            }
            val input = resolver.openInputStream(uri.toUnderlyingZipUri()) ?: throw IOException("Cannot open $uri")
            val zip = ZipInputStream(input.buffered())
            try {
                var entry = zip.nextEntry
                while (entry != null && entry.name != entryName) {
                    entry = zip.nextEntry
                }
                if (entry == null) throw IOException("ZIP entry not found: $entryName")
                if (entry.isDirectory) throw IOException("ZIP entry is a directory: $entryName")
            } catch (e: Throwable) {
                zip.close()
                throw e
            }
            return zip
        }

        /** The uncompressed size of the entry a `zip+content` [uri] points at, or null when unknown or missing. */
        @Blocking
        fun entrySize(resolver: ContentResolver, uri: Uri): Long? {
            val entryName = uri.fragment ?: return null
            acquireCached(resolver, uri.toUnderlyingZipUri())?.let { cached ->
                try {
                    return cached.archive.fileSystem.metadataOrNull(entryName.toZipEntryPath())?.size
                } finally {
                    releaseCached(cached)
                }
            }
            val input = resolver.openInputStream(uri.toUnderlyingZipUri()) ?: return null
            return ZipInputStream(input.buffered()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null && entry.name != entryName) {
                    entry = zip.nextEntry
                }
                entry?.size
            }
        }
    }
}
