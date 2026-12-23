package org.skepsun.kototoro.reader.mangatranslate

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * One CBZ per translated chapter, in a folder named after the manga, laid out like a downloaded
 * chapter: `<translation root>/Translated/<manga title>/<chapter no>_<chapter name>.cbz`.
 *
 * A stored page keeps the name it already had in the old store: `<key>.jpg` is the rendered page and
 * `<key>.json` its blocks. Repacking the old store is therefore a move, not a rewrite: nothing is
 * re-hashed, re-OCR'd or re-rendered.
 *
 * The archive's entries are the chapter's page list, and the archive existing is the chapter's mark,
 * so a pinned chapter no longer needs its own `pages-<id>.txt` and `chapter-<id>.done` files.
 *
 * One index file at the store root maps a chapter id to its archive, so "is this chapter translated"
 * is a map lookup for every chapter on a screen instead of a stat per chapter.
 */
class TranslateArchive(context: Context) {

    private val appContext = context.applicationContext

    private val index = ConcurrentHashMap<Long, String>()

    @Volatile
    private var indexLoaded = false

    private val entryCache = ConcurrentHashMap<Long, Set<String>>()

    /** A chapter's page ids in reading order, read from its archive once. */
    private val orderCache = ConcurrentHashMap<Long, List<Long>>()

    /** A stored page's name to the chapter that holds it, so a page lookup stays a map lookup. */
    private val keyIndex = ConcurrentHashMap<String, Long>()

    @Volatile
    private var keysLoaded = false

    /** Where archives live: beside the scratch cache, under the folder the user picked. */
    fun root(): File = File(TranslateSettings.storageRoot(appContext), TRANSLATED_DIR)

    fun mangaDir(mangaTitle: String): File = File(root(), safeName(mangaTitle))

    private fun loadIndex(): Map<Long, String> {
        if (indexLoaded) return index
        synchronized(this) {
            if (!indexLoaded) {
                val file = File(root(), INDEX_NAME)
                runCatching {
                    if (file.isFile) {
                        val json = JSONObject(file.readText())
                        for (key in json.keys()) {
                            val chapterId = key.toLongOrNull() ?: continue
                            val path = json.optString(key)
                            if (path.isNotEmpty()) index[chapterId] = path
                        }
                    }
                }
                indexLoaded = true
            }
        }
        return index
    }

    private fun saveIndex() {
        synchronized(this) {
            runCatching {
                val dir = root().apply { mkdirs() }
                val json = JSONObject()
                for ((chapterId, path) in loadIndex()) json.put(chapterId.toString(), path)
                File(dir, INDEX_NAME).writeText(json.toString())
            }
        }
    }

    fun count(): Int = loadIndex().size

    private fun loadKeys(): Map<String, Long> {
        if (keysLoaded) return keyIndex
        synchronized(this) {
            if (!keysLoaded) {
                val file = File(root(), KEYS_NAME)
                runCatching {
                    if (file.isFile) {
                        val json = JSONObject(file.readText())
                        for (key in json.keys()) {
                            val chapterId = json.optLong(key, 0L)
                            if (chapterId != 0L) keyIndex[key] = chapterId
                        }
                    }
                }
                keysLoaded = true
            }
        }
        return keyIndex
    }

    private fun saveKeys() {
        synchronized(this) {
            runCatching {
                val dir = root().apply { mkdirs() }
                val json = JSONObject()
                for ((key, chapterId) in loadKeys()) json.put(key, chapterId)
                File(dir, KEYS_NAME).writeText(json.toString())
            }
        }
    }

    /** The chapter that holds this stored page, or null when no archive has it. */
    fun chapterOfKey(key: String): Long? {
        val chapterId = loadKeys()[key] ?: return null
        if (archiveOf(chapterId)?.isFile == true) return chapterId
        // The archive was deleted outside the app: the key index must not keep
        // claiming the page (and its chapter) is translated.
        pruneChapter(chapterId)
        return null
    }

    fun archiveOf(chapterId: Long): File? = loadIndex()[chapterId]?.let { File(root(), it) }

    fun isArchived(chapterId: Long): Boolean {
        if (archiveOf(chapterId)?.isFile == true) return true
        if (loadIndex().containsKey(chapterId)) pruneChapter(chapterId)
        return false
    }

    /** Forgets a chapter whose archive file is gone, in memory and in both index files. */
    private fun pruneChapter(chapterId: Long) {
        entryCache.remove(chapterId)
        orderCache.remove(chapterId)
        var changed = index.remove(chapterId) != null
        if (keyIndex.values.removeAll { it == chapterId }) changed = true
        if (changed) {
            saveIndex()
            saveKeys()
        }
    }

    /** The entry names of one chapter's archive, read once per chapter. */
    fun entries(chapterId: Long): Set<String> {
        entryCache[chapterId]?.let { return it }
        val archive = archiveOf(chapterId)?.takeIf { it.isFile } ?: run {
            if (loadIndex().containsKey(chapterId)) pruneChapter(chapterId)
            return emptySet()
        }
        val names = runCatching {
            ZipFile(archive).use { zip -> zip.entries().asSequence().map { it.name }.toSet() }
        }.getOrDefault(emptySet())
        entryCache[chapterId] = names
        return names
    }

    /** The pages of a chapter that are stored in it. */
    fun storedKeys(chapterId: Long): Set<String> =
        entries(chapterId).asSequence().filter { it.endsWith(".jpg") }.map { it.substringBeforeLast('.') }.toSet()

    /**
     * One stored page, extracted next to the app so the renderer has a file to point at. The
     * extracted pages are kept for the chapter being read and dropped when it closes.
     */
    fun extractPage(chapterId: Long, key: String): File? {
        val archive = archiveOf(chapterId) ?: return null
        val target = File(File(File(appContext.cacheDir, EXTRACT_DIR), chapterId.toString()), "$key.jpg")
        if (target.isFile && target.length() > 0L) return target
        if (!entries(chapterId).contains("$key.jpg")) return null
        target.parentFile?.mkdirs()
        return runCatching {
            ZipFile(archive).use { zip ->
                val entry = zip.getEntry("$key.jpg") ?: return null
                zip.getInputStream(entry).use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            }
            target.takeIf { it.length() > 0L }
        }.getOrNull()
    }

    /**
     * The chapter's page ids in reading order, as packed into the archive, or null for
     * an archive packed before the order was stored. This is what lets a page opened
     * from the downloaded copy (local page id) find the translation stored under the
     * source's page id: same chapter, same index.
     */
    fun readOrder(chapterId: Long): List<Long>? {
        orderCache[chapterId]?.let { return it }
        val archive = archiveOf(chapterId) ?: return null
        if (!entries(chapterId).contains(ORDER_ENTRY)) return null
        val order = runCatching {
            ZipFile(archive).use { zip ->
                val entry = zip.getEntry(ORDER_ENTRY) ?: return null
                zip.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
            }.split(',').mapNotNull { it.trim().toLongOrNull() }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        if (order != null) orderCache[chapterId] = order
        return order
    }

    fun readBlocks(chapterId: Long, key: String): String? {
        val archive = archiveOf(chapterId) ?: return null
        if (!entries(chapterId).contains("$key.json")) return null
        return runCatching {
            ZipFile(archive).use { zip ->
                val entry = zip.getEntry("$key.json") ?: return null
                zip.getInputStream(entry).use { it.readBytes().toString(Charsets.UTF_8) }
            }
        }.getOrNull()
    }

    fun forgetChapter(chapterId: Long) {
        entryCache.remove(chapterId)
        File(File(appContext.cacheDir, EXTRACT_DIR), chapterId.toString()).deleteRecursively()
    }

    /** Drops every extracted page: called when the reader leaves the chapter. */
    fun dropExtracted() {
        File(appContext.cacheDir, EXTRACT_DIR).deleteRecursively()
    }

    /** Where a chapter is assembled before it becomes one file. */
    fun stageDir(chapterId: Long): File = File(File(appContext.cacheDir, STAGE_DIR), chapterId.toString())

    fun stagePage(chapterId: Long, key: String, jpg: File, json: File): Boolean = runCatching {
        val dir = stageDir(chapterId).apply { mkdirs() }
        if (json.isFile) json.copyTo(File(dir, "$key.json"), overwrite = true)
        jpg.copyTo(File(dir, "$key.jpg"), overwrite = true)
        true
    }.getOrDefault(false)

    /** Stages every page the chapter's archive already holds, for a repack. */
    fun stageArchived(chapterId: Long): Int {
        val archive = archiveOf(chapterId) ?: return 0
        val dir = stageDir(chapterId).apply { mkdirs() }
        var staged = 0
        runCatching {
            ZipFile(archive).use { zip ->
                for (entry in zip.entries()) {
                    if (entry.name == COMIC_INFO) continue
                    zip.getInputStream(entry).use { input ->
                        File(dir, entry.name).outputStream().use { output -> input.copyTo(output) }
                    }
                    if (entry.name.endsWith(".jpg")) staged++
                }
            }
        }
        return staged
    }

    fun stagedKeys(chapterId: Long): Set<String> =
        stageDir(chapterId).list()?.asSequence().orEmpty()
            .filter { it.endsWith(".jpg") }
            .map { it.substringBeforeLast('.') }
            .toSet()

    /**
     * Turns a chapter's staging folder into one archive. The archive is written under a temporary
     * name and renamed into place, so a killed job can never leave a half written CBZ that the
     * chapter list would count as finished.
     */
    fun finalizeChapter(
        mangaTitle: String,
        chapterId: Long,
        chapterNo: String?,
        chapterName: String?,
        orderedPageIds: List<Long> = emptyList(),
    ): File? {
        val staged = stageDir(chapterId)
        val pictures = staged.listFiles()?.filter { it.isFile && it.name.endsWith(".jpg") }.orEmpty()
        if (pictures.isEmpty()) return null
        val existing = archiveOf(chapterId)?.takeIf { it.isFile }
        val dir = (existing?.parentFile ?: mangaDir(mangaTitle)).apply { mkdirs() }
        val name = existing?.name ?: uniqueName(dir, archiveName(chapterNo, chapterName))
        val target = File(dir, name)
        val temporary = File(dir, "$name.part")
        val written = runCatching {
            ZipOutputStream(temporary.outputStream().buffered()).use { zip ->
                zip.putNextEntry(ZipEntry(COMIC_INFO))
                zip.write(comicInfo(chapterId, chapterNo, chapterName, pictures.size).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                // The page order, so a page opened from the downloaded copy can find
                // its translation by chapter + index whatever id form it carries.
                val order = orderedPageIds.ifEmpty {
                    File(staged, ORDER_ENTRY).takeIf { it.isFile }
                        ?.readText()?.split(',')?.mapNotNull { it.trim().toLongOrNull() }
                        .orEmpty()
                }
                if (order.isNotEmpty()) {
                    zip.putNextEntry(ZipEntry(ORDER_ENTRY))
                    zip.write(order.joinToString(",").toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
                for (picture in pictures.sortedBy { it.name }) {
                    val key = picture.name.substringBeforeLast('.')
                    zip.putNextEntry(
                        ZipEntry("$key.jpg").apply {
                            // A JPEG is already compressed: storing it keeps the archive the same
                            // size as the loose files were and makes writing it much cheaper.
                            method = ZipEntry.STORED
                            size = picture.length()
                            compressedSize = picture.length()
                            crc = crcOf(picture)
                        },
                    )
                    picture.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                    val blocks = File(staged, "$key.json")
                    if (blocks.isFile) {
                        zip.putNextEntry(ZipEntry("$key.json"))
                        blocks.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
            }
            true
        }.getOrDefault(false)
        if (!written) {
            temporary.delete()
            return null
        }
        // Read the archive back before anything is deleted anywhere: a chapter is never lost to a
        // file that was written but cannot be read.
        val verified = runCatching {
            ZipFile(temporary).use { zip ->
                val names = zip.entries().asSequence().map { it.name }.toSet()
                pictures.all { names.contains(it.name) }
            }
        }.getOrDefault(false)
        if (!verified) {
            temporary.delete()
            return null
        }
        if (target.isFile) target.delete()
        if (!temporary.renameTo(target)) {
            temporary.delete()
            return null
        }
        val relative = existing?.let { loadIndex()[chapterId] }
            ?: File(safeName(mangaTitle), name).path
        index[chapterId] = relative
        saveIndex()
        for (picture in pictures) {
            keyIndex[picture.name.substringBeforeLast('.')] = chapterId
        }
        saveKeys()
        entryCache.remove(chapterId)
        orderCache.remove(chapterId)
        staged.deleteRecursively()
        return target
    }

    /** Forgets every archive in memory, for when the store itself has just been cleared. */
    fun forgetAll() {
        index.clear()
        keyIndex.clear()
        entryCache.clear()
        orderCache.clear()
        indexLoaded = false
        keysLoaded = false
    }

    fun deleteChapter(chapterId: Long): Boolean {
        val archive = archiveOf(chapterId)
        forgetChapter(chapterId)
        stageDir(chapterId).deleteRecursively()
        val deleted = archive?.delete() == true
        if (index.remove(chapterId) != null) saveIndex()
        if (keyIndex.values.removeAll { it == chapterId }) saveKeys()
        return deleted
    }

    fun sizeBytes(): Long = runCatching {
        root().walkTopDown().filter { it.isFile && !it.name.startsWith(".") }.sumOf { it.length() }
    }.getOrDefault(0L)

    private fun uniqueName(dir: File, name: String): String {
        if (!File(dir, name).isFile) return name
        val base = name.substringBeforeLast('.')
        var counter = 2
        while (File(dir, "$base ($counter).cbz").isFile) counter++
        return "$base ($counter).cbz"
    }

    private fun comicInfo(chapterId: Long, chapterNo: String?, chapterName: String?, pages: Int): String {
        fun escape(raw: String?) = (raw ?: "")
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        return buildString {
            append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
            append("<ComicInfo>\n")
            append("  <Title>").append(escape(chapterName)).append("</Title>\n")
            append("  <Number>").append(escape(chapterNo)).append("</Number>\n")
            append("  <PageCount>").append(pages).append("</PageCount>\n")
            append("  <Notes>kotolite chapter ").append(chapterId).append("</Notes>\n")
            append("</ComicInfo>\n")
        }
    }

    private fun crcOf(file: File): Long {
        val crc = CRC32()
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                crc.update(buffer, 0, read)
            }
        }
        return crc.value
    }

    private fun archiveName(chapterNo: String?, chapterName: String?): String {
        val number = safeName(chapterNo.orEmpty())
        val title = safeName(chapterName.orEmpty())
        val base = when {
            number.isNotEmpty() && title.isNotEmpty() -> number + "_" + title
            number.isNotEmpty() -> number
            title.isNotEmpty() -> title
            else -> "chapter"
        }
        return "$base$ARCHIVE_SUFFIX"
    }

    /** A name a file manager and a backup tool both accept. */
    fun safeName(raw: String): String = raw
        .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
        .replace(Regex("\\s+"), " ")
        .trim()
        .trimEnd('.')
        .take(MAX_NAME)

    private companion object {
        const val TRANSLATED_DIR = "Translated"
        const val INDEX_NAME = ".index.json"
        const val KEYS_NAME = ".keys.json"
        const val ARCHIVE_SUFFIX = ".cbz"
        const val COMIC_INFO = "ComicInfo.xml"
        const val ORDER_ENTRY = ".pages.txt"
        const val STAGE_DIR = "translate-staging"
        const val EXTRACT_DIR = "translate-extract"
        const val MAX_NAME = 96
    }
}
