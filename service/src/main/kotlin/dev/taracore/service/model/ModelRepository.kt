package dev.taracore.service.model

import android.app.ActivityManager
import android.content.Context
import android.os.StatFs
import android.util.Log
import androidx.room.Room
import dev.taracore.api.ModelInfo
import dev.taracore.service.model.CatalogLoader.toEntity
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * The registry: what models exist, which are on disk, and whether one will fit.
 *
 * Files live in `getExternalFilesDir("models")` -- app-private, removed on uninstall,
 * and on the volume that actually has room for several gigabytes. Room holds the
 * metadata; the filesystem is the source of truth for existence, and [sync]
 * reconciles the two on every start (a user can delete files with a file manager).
 */
class ModelRepository(private val context: Context) {

    companion object {
        private const val TAG = "TaraCore/Models"
        private const val MODELS_DIR = "models"

        /** Refuse a download unless free space is at least size * this. */
        const val FREE_SPACE_HEADROOM = 1.1

        /**
         * Fraction of total RAM a model may claim before we call it too big for the
         * device. The rest is the system, the launcher and whatever the user is
         * actually doing.
         */
        const val DEVICE_MEMORY_CEILING = 0.75
    }

    private val db: ModelDatabase by lazy {
        Room.databaseBuilder(context.applicationContext, ModelDatabase::class.java, "taracore-models")
            // The registry is a cache of the catalog plus file locations; if a future
            // schema change makes migration awkward, rebuilding it costs nothing but
            // a rescan. Downloaded files are never touched by this.
            .fallbackToDestructiveMigration()
            .build()
    }

    private val dao get() = db.modelDao()

    val modelsDir: File
        get() = File(context.getExternalFilesDir(null), MODELS_DIR).apply { mkdirs() }

    fun observeAll(): Flow<List<ModelEntity>> = dao.observeAll()

    fun observeModelInfo(): Flow<List<ModelInfo>> = dao.observeAll().map { list ->
        list.map { it.toModelInfo(loadedId = null) }
    }

    /**
     * Seed from `catalog.json`, then reconcile against the filesystem.
     *
     * Catalog rows are inserted with IGNORE so a user's own edits and side-loaded
     * models survive an app update that ships a new catalog.
     */
    suspend fun sync() = withContext(Dispatchers.IO) {
        val catalog = CatalogLoader.load(context)
        if (catalog.isNotEmpty()) {
            val existing = dao.all().associateBy { it.id }
            for (entry in catalog) {
                val fresh = entry.toEntity()
                val row = existing[entry.id]
                when {
                    row == null -> dao.upsert(fresh)

                    // The user owns this row, not the catalogue. Never touch it.
                    row.userSupplied -> Unit

                    // Insert-if-absent was not enough. A catalogue row seeded by an
                    // older version keeps whatever it was seeded with, for good, so
                    // an entry that ships a digest it previously lacked -- or a
                    // corrected size, description, or `recommended` -- would reach
                    // new installs only. Everything the catalogue owns is refreshed
                    // here; where the file actually is, and when it arrived, is ours
                    // and is carried across.
                    else -> dao.upsert(fresh.copy(path = row.path, downloadedAt = row.downloadedAt))
                }
            }
        }

        val dir = modelsDir
        val onDisk = dir.listFiles { f -> f.isFile && f.extension == "gguf" }
            ?.associateBy { it.name }.orEmpty()

        for (entity in dao.all()) {
            val expected = File(dir, "${entity.id}.gguf")
            when {
                // Registered as downloaded but the file is gone: someone deleted it.
                entity.path != null && !File(entity.path).isFile -> {
                    Log.i(TAG, "${entity.id}: file vanished, marking not downloaded")
                    dao.markNotDownloaded(entity.id)
                }
                entity.path == null && expected.isFile -> {
                    Log.i(TAG, "${entity.id}: found ${expected.name} on disk, registering")
                    dao.markDownloaded(entity.id, expected.absolutePath, expected.lastModified())
                }
            }
        }

        // Side-loaded GGUFs the catalog knows nothing about. Adopting them means a
        // user can drop a file in over adb and see it in the picker.
        val known = dao.all().mapNotNull { it.path?.let(::File)?.name }.toSet()
        for ((name, file) in onDisk) {
            if (name in known) continue
            val id = file.nameWithoutExtension
            if (dao.byId(id) != null) continue
            Log.i(TAG, "adopting side-loaded model $name")
            dao.upsert(
                ModelEntity(
                    id = id,
                    displayName = id,
                    family = "Side-loaded",
                    quant = guessQuant(name),
                    url = "",
                    sizeBytes = file.length(),
                    sha256 = "",
                    ctxDefault = 4096,
                    estRamBytes = (file.length() * 1.15).toLong() + 220L * 1024 * 1024,
                    license = "unknown",
                    description = "Added by hand to ${dir.absolutePath}",
                    path = file.absolutePath,
                    downloadedAt = file.lastModified(),
                    userSupplied = true,
                )
            )
        }
    }

    // ------------------------------------------------------- user-added models

    /**
     * Register a model the user pasted a link to, ready to download.
     *
     * The metadata comes from a HEAD request rather than from the user: they should
     * not have to know their model's size, and they cannot know its digest.
     *
     * Hugging Face returns `x-linked-etag`, which for a file in LFS is that file's
     * SHA-256, so a model added from a Hugging Face link gets pinned and verified on
     * download exactly like a catalogue entry. Anywhere else there is nothing to pin
     * and [ModelEntity.sha256] stays empty, which the Models screen says plainly --
     * the alternative, inventing a digest from the bytes we just downloaded, would
     * verify nothing while looking like it verified something.
     */
    suspend fun addUserModel(rawUrl: String, name: String? = null): AddModelResult =
        withContext(Dispatchers.IO) {
            val parsed = ModelSourceParser.parse(rawUrl)
            if (parsed is ParsedModel.Rejected) return@withContext AddModelResult.Rejected(parsed.reason)
            val source = (parsed as ParsedModel.Ok).source

            dao.all().firstOrNull { it.url.equals(source.downloadUrl, ignoreCase = true) }?.let {
                return@withContext AddModelResult.AlreadyPresent(it.id, it.displayName)
            }

            val meta = runCatching { probe(source.downloadUrl) }
                .getOrElse { return@withContext AddModelResult.Rejected(
                    "Could not reach that link: ${it.message ?: "no answer from the server"}"
                ) }

            if (meta == null) {
                return@withContext AddModelResult.Rejected(
                    "The server would not say what is at that link. Check the address is a direct link to a .gguf file."
                )
            }

            val id = ModelSourceParser.uniqueId(source.id, dao.all().map { it.id }.toSet())
            val ctx = 4096
            val entity = ModelEntity(
                id = id,
                displayName = name?.trim()?.ifBlank { null } ?: source.suggestedName,
                family = source.huggingFaceRepo?.substringBefore('/') ?: "Added by you",
                quant = guessQuant(source.fileName),
                url = source.downloadUrl,
                sizeBytes = meta.sizeBytes,
                sha256 = meta.sha256.orEmpty(),
                ctxDefault = ctx,
                // Same shape as the catalogue's estimate: the weights are mmap'd, so
                // what has to be resident is the KV cache, buffers and tokenizer.
                estRamBytes = (meta.sizeBytes * 1.06).toLong() + 400L * 1000 * 1000,
                license = "Set by whoever published it",
                description = source.huggingFaceRepo
                    ?.let { "Added by you, from $it." }
                    ?: "Added by you.",
                userSupplied = true,
            )
            dao.upsert(entity)
            Log.i(TAG, "added user model $id (${meta.sizeBytes} bytes, " +
                "digest ${if (meta.sha256 != null) "pinned" else "unavailable"})")
            AddModelResult.Added(id, entity.displayName, verified = meta.sha256 != null)
        }

    /** Size and, where the host offers one, the digest for a download URL. */
    private data class RemoteFile(val sizeBytes: Long, val sha256: String?)

    private fun probe(url: String): RemoteFile? {
        val request = Request.Builder().url(url).head().build()
        probeClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val size = response.header("x-linked-size")?.toLongOrNull()
                ?: response.header("content-length")?.toLongOrNull()
                ?: 0L

            // Only x-linked-etag. The plain etag on the redirected CDN response is a
            // Xet content hash, not a SHA-256, and pinning it would fail every
            // download with a checksum mismatch the user cannot do anything about.
            val digest = response.header("x-linked-etag")
                ?.trim('"', 'W', '/', ' ')
                ?.lowercase()
                ?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }

            return RemoteFile(size, digest)
        }
    }

    /** Follows redirects, so the probe lands on whichever CDN actually has the file. */
    private val probeClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    suspend fun byId(id: String): ModelEntity? = withContext(Dispatchers.IO) { dao.byId(id) }

    suspend fun all(): List<ModelEntity> = withContext(Dispatchers.IO) { dao.all() }

    suspend fun downloaded(): List<ModelEntity> = withContext(Dispatchers.IO) { dao.downloaded() }

    /** The model to use when the user has not picked one. See [ModelDao.bestDownloaded]. */
    suspend fun bestDownloaded(): ModelEntity? =
        withContext(Dispatchers.IO) { dao.bestDownloaded() }

    suspend fun listModelInfo(loadedId: String?): List<ModelInfo> =
        withContext(Dispatchers.IO) { dao.all().map { it.toModelInfo(loadedId) } }

    fun targetFileFor(entity: ModelEntity): File = File(modelsDir, "${entity.id}.gguf")

    suspend fun markDownloaded(id: String, file: File) = withContext(Dispatchers.IO) {
        dao.markDownloaded(id, file.absolutePath, System.currentTimeMillis())
    }

    /** Delete the weights, keeping the catalog row so it can be re-downloaded. */
    suspend fun delete(id: String): Boolean = withContext(Dispatchers.IO) {
        val entity = dao.byId(id) ?: return@withContext false
        val removed = entity.path?.let { File(it).delete() } ?: false
        dao.markNotDownloaded(id)
        if (entity.userSupplied) dao.deleteUserSupplied(id)
        Log.i(TAG, "deleted $id (file removed: $removed)")
        removed
    }

    // ------------------------------------------------------------ capacity

    /** Free bytes on the volume holding [modelsDir]. */
    fun freeSpaceBytes(): Long = runCatching {
        val stat = StatFs(modelsDir.absolutePath)
        stat.availableBlocksLong * stat.blockSizeLong
    }.getOrDefault(0L)

    fun availableMemoryBytes(): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.availMem
    }

    fun totalMemoryBytes(): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.totalMem
    }

    /** Whether there is room to download, with the 10% headroom applied. */
    fun hasSpaceFor(sizeBytes: Long): Boolean =
        freeSpaceBytes() >= (sizeBytes * FREE_SPACE_HEADROOM).toLong()

    /**
     * The part of a model's footprint that has to be real, resident memory.
     *
     * The weights do not: they are mmap'd, so they are clean file-backed pages the
     * kernel can drop and re-read from storage at will. What cannot be paged out is
     * the KV cache, the compute buffers and the tokenizer -- anonymous memory, which
     * for a 2B model at 4096 context is a few hundred megabytes rather than gigabytes.
     */
    fun nonEvictableBytes(entity: ModelEntity): Long =
        (entity.estRamBytes - entity.sizeBytes).coerceAtLeast(64L * 1000 * 1000)

    /**
     * Whether this device can run the model at all.
     *
     * Measured against *total* memory, not available memory. This was wrong before
     * and wrong in the worst direction: comparing the whole footprint against
     * `availMem` declared Gemma 2 2B unusable on an 8 GB phone with 1.6 GB free, and
     * it then loaded and ran perfectly, because mmap'd weights simply do not need
     * free RAM. The warning was discouraging people from models that work.
     *
     * The 75% ceiling leaves room for the system and whatever else is in the
     * foreground. Above it the kernel would spend its time evicting the model's own
     * pages, which is thrashing rather than running.
     */
    fun fitsOnThisDevice(entity: ModelEntity): Boolean =
        entity.estRamBytes <= (totalMemoryBytes() * DEVICE_MEMORY_CEILING).toLong()

    /**
     * Whether it will run *well right now*, as opposed to at all.
     *
     * Only the non-evictable part has to be available: everything else can be paged
     * in on demand. False means "expect it to be slow until something closes", not
     * "this will fail".
     */
    fun runsWellRightNow(entity: ModelEntity): Boolean =
        nonEvictableBytes(entity) <= availableMemoryBytes()

    private fun guessQuant(fileName: String): String {
        val n = fileName.uppercase()
        return listOf("Q2_K", "Q3_K_S", "Q3_K_M", "Q3_K_L", "Q4_0", "Q4_K_S", "Q4_K_M",
            "Q5_K_S", "Q5_K_M", "Q6_K", "Q8_0", "F16", "BF16", "F32")
            .firstOrNull { it in n } ?: "unknown"
    }
}

fun ModelEntity.toModelInfo(loadedId: String?) = ModelInfo(
    id = id,
    displayName = displayName,
    family = family,
    quant = quant,
    sizeBytes = sizeBytes,
    estRamBytes = estRamBytes,
    ctxDefault = ctxDefault,
    downloaded = downloaded,
    loaded = id == loadedId,
    license = license,
)
