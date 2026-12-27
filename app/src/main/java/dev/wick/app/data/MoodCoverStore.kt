package dev.wick.app.data

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Security-hardened, constant-memory local store and bounded LRU cache for CustomMood covers.
 *
 * Defenses & performance guarantees enforced on every import and lookup:
 * 1. Content-URI only (rejects file://, http://, data:).
 * 2. Strict raster MIME allowlist + magic-byte sniffing on the first 16 bytes (rejects SVG/PDF/HTML/ZIP/MP4).
 * 3. Streaming 16 KB bounded copy to private temp file (<= 20 MB, constant ~16 KB heap, zero ByteArrayOutputStream amplification).
 * 4. Bounds-first decode (inJustDecodeBounds) with max dimension/megapixel caps (pixel-bomb defense).
 * 5. Center-crop region decode via BitmapRegionDecoder + bounded RGB_565 inSampleSize (prevents extreme-aspect bitmap bombs).
 * 6. Fresh 480x320 opaque WebP re-encode (strips all EXIF/GPS/metadata) and atomic rename.
 * 7. Strict filename regex + canonical path confinement inside app-private filesDir/moods/.
 * 8. Process-wide bounded RGB_565 LRU cache with Frame-0 synchronous hits, off-main-thread deletion, and orphan pruning.
 */
object MoodCoverStore {

    const val TARGET_WIDTH = 480
    const val TARGET_HEIGHT = 320
    const val MAX_INPUT_BYTES = 20 * 1024 * 1024 // 20 MB
    const val MAX_SOURCE_DIMENSION = 12_000
    const val MAX_SOURCE_PIXELS = 64_000_000L // 64 MP
    const val STREAM_BUFFER_BYTES = 16 * 1024 // 16 KB fixed streaming buffer
    const val MAX_DECODED_DIMENSION = 1920
    const val MAX_DECODED_PIXELS = 524_288L // 512 KiPixels (<= 1.0 MiB at RGB_565)
    const val PRESET_THUMB_SAMPLE_SIZE = 2 // 480x320 -> 240x160 RGB_565 (75 KiB vs 600 KiB = 8x smaller)

    private const val MOODS_DIR = "moods"
    private const val MAX_SAVED_COVER_BYTES = 2 * 1024 * 1024L
    private const val MAX_SAMPLE_SIZE = 1024
    private const val MAGIC_HEADER_BYTES = 16
    private const val MIN_MAGIC_BYTES = 12
    private const val OPAQUE_BACKDROP_COLOR = 0xFF0B0E17.toInt()
    private const val MIN_COVER_CACHE_BYTES = 6 * 1024 * 1024 // 6 MiB on ultra-low-RAM phones
    private const val MAX_COVER_CACHE_BYTES = 16 * 1024 * 1024 // 16 MiB (fits 50 x 300 KiB RGB_565 covers)
    private const val PRESET_THUMB_CACHE_MAX_BYTES = 2 * 1024 * 1024 // 2 MiB (fits all 16 x 75 KiB thumbs)

    private val SAFE_FILENAME = Regex("^[a-zA-Z0-9_-]{1,64}\\.webp$")

    private val ALLOWED_MIME_TYPES = setOf(
        "image/jpeg",
        "image/jpg",
        "image/png",
        "image/webp",
        "image/heic",
        "image/heif",
        "image/avif",
    )

    private val ALLOWED_ISOBMFF_BRANDS = setOf(
        "heic",
        "heix",
        "hevc",
        "hevx",
        "heim",
        "heis",
        "hevm",
        "hevs",
        "mif1",
        "msf1",
        "miaf",
        "avif",
        "avis",
    )

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlightFiles: MutableSet<String> = ConcurrentHashMap.newKeySet()

    internal val coverCacheBudgetBytes: Int = computeDefaultCoverCacheBudget()
    private val coverCache = BoundedByteLruCache<Bitmap>(coverCacheBudgetBytes, ::bitmapSizeBytes)
    private val presetThumbCache = BoundedByteLruCache<Bitmap>(PRESET_THUMB_CACHE_MAX_BYTES, ::bitmapSizeBytes)

    sealed class ImportResult {
        data class Success(val fileName: String) : ImportResult()
        data class Failure(val reason: String) : ImportResult()
    }

    internal sealed class StreamResult {
        data class Success(val bytesWritten: Long) : StreamResult()
        data object Empty : StreamResult()
        data object TooLarge : StreamResult()
        data object UnsupportedMagic : StreamResult()
        data object IoError : StreamResult()
    }

    /** Pure-JVM rectangle representation for center-crop math and unit testability. */
    data class CropBounds(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)

        fun toAndroidRect(): Rect = Rect(left, top, right, bottom)
    }

    internal data class CacheStats(
        val hits: Long,
        val misses: Long,
        val evictions: Long,
        val sizeBytes: Int,
        val entryCount: Int,
        val maxBytes: Int,
    ) {
        val totalLookups: Long get() = hits + misses
        val hitRate: Double get() = if (totalLookups == 0L) 0.0 else hits.toDouble() / totalLookups.toDouble()
    }

    /**
     * Thread-safe, byte-bounded LRU cache implemented on pure-JVM LinkedHashMap so it works
     * identically on Android runtime and JVM unit tests.
     */
    internal class BoundedByteLruCache<V : Any>(
        val maxBytes: Int,
        private val sizeOfValue: (V) -> Int,
    ) {
        private val map = LinkedHashMap<String, V>(32, 0.75f, true)
        private var currentBytes: Int = 0
        private var hits: Long = 0L
        private var misses: Long = 0L
        private var evictions: Long = 0L

        @Synchronized
        fun get(key: String): V? {
            val value = map[key]
            if (value != null) {
                hits++
            } else {
                misses++
            }
            return value
        }

        @Synchronized
        fun put(key: String, value: V): V? {
            val size = sizeOfValue(value).coerceAtLeast(1)
            if (size > maxBytes) {
                val old = map.remove(key)
                if (old != null) currentBytes -= sizeOfValue(old).coerceAtLeast(1)
                return old
            }
            val previous = map.put(key, value)
            if (previous != null) {
                currentBytes -= sizeOfValue(previous).coerceAtLeast(1)
            }
            currentBytes += size
            trimToSize(maxBytes)
            return previous
        }

        @Synchronized
        fun remove(key: String): V? {
            val removed = map.remove(key)
            if (removed != null) {
                currentBytes -= sizeOfValue(removed).coerceAtLeast(1)
            }
            return removed
        }

        @Synchronized
        fun removeMatching(predicate: (String) -> Boolean): Int {
            var count = 0
            val iter = map.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (predicate(entry.key)) {
                    currentBytes -= sizeOfValue(entry.value).coerceAtLeast(1)
                    iter.remove()
                    count++
                }
            }
            return count
        }

        @Synchronized
        fun clear() {
            map.clear()
            currentBytes = 0
        }

        @Synchronized
        fun sizeBytes(): Int = currentBytes

        @Synchronized
        fun entryCount(): Int = map.size

        @Synchronized
        fun stats(): CacheStats = CacheStats(
            hits = hits,
            misses = misses,
            evictions = evictions,
            sizeBytes = currentBytes,
            entryCount = map.size,
            maxBytes = maxBytes,
        )

        @Synchronized
        fun resetStats() {
            hits = 0L
            misses = 0L
            evictions = 0L
        }

        private fun trimToSize(maxSize: Int) {
            val iter = map.entries.iterator()
            while (currentBytes > maxSize && iter.hasNext()) {
                val eldest = iter.next()
                currentBytes -= sizeOfValue(eldest.value).coerceAtLeast(1)
                iter.remove()
                evictions++
            }
        }
    }

    private fun computeDefaultCoverCacheBudget(): Int {
        val heapBudget = (Runtime.getRuntime().maxMemory() / 16L)
            .coerceIn(MIN_COVER_CACHE_BYTES.toLong(), MAX_COVER_CACHE_BYTES.toLong())
        return heapBudget.toInt()
    }

    private fun bitmapSizeBytes(bitmap: Bitmap): Int {
        val alloc = runCatching { bitmap.allocationByteCount }.getOrDefault(0)
        if (alloc > 0) return alloc
        val bpp = if (bitmap.config == Bitmap.Config.RGB_565) 2 else 4
        return (bitmap.width * bitmap.height * bpp).coerceAtLeast(1)
    }

    internal fun cacheKey(fileName: String, reqWidth: Int = TARGET_WIDTH, reqHeight: Int = TARGET_HEIGHT): String =
        if (reqWidth == TARGET_WIDTH && reqHeight == TARGET_HEIGHT) fileName else "$fileName:${reqWidth}x${reqHeight}"

    /** Pure validator: only flat alphanumeric/dash/underscore `.webp` filenames are ever accepted. */
    fun isValidCoverFileName(fileName: String?): Boolean {
        if (fileName.isNullOrBlank()) return false
        if (fileName.contains('/') || fileName.contains('\\') || fileName.contains("..")) return false
        return SAFE_FILENAME.matches(fileName)
    }

    /** Pure validator: only raster image MIME types are permitted (explicitly excludes SVG). */
    fun isAllowedMimeType(mimeType: String?): Boolean {
        if (mimeType.isNullOrBlank()) return false
        return mimeType.trim().lowercase() in ALLOWED_MIME_TYPES
    }

    /** Pure validator: verifies leading magic bytes belong to JPEG, PNG, WebP, HEIC/HEIF, or AVIF. */
    fun hasAllowedImageMagic(header: ByteArray, length: Int = header.size): Boolean {
        if (length < 3) return false
        // JPEG: FF D8 FF
        if (header[0] == 0xFF.toByte() && header[1] == 0xD8.toByte() && header[2] == 0xFF.toByte()) {
            return true
        }
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (length >= 8 &&
            header[0] == 0x89.toByte() &&
            header[1] == 0x50.toByte() &&
            header[2] == 0x4E.toByte() &&
            header[3] == 0x47.toByte() &&
            header[4] == 0x0D.toByte() &&
            header[5] == 0x0A.toByte() &&
            header[6] == 0x1A.toByte() &&
            header[7] == 0x0A.toByte()
        ) {
            return true
        }
        // WebP: RIFF....WEBP
        if (length >= 12 &&
            header[0] == 0x52.toByte() &&
            header[1] == 0x49.toByte() &&
            header[2] == 0x46.toByte() &&
            header[3] == 0x46.toByte() &&
            header[8] == 0x57.toByte() &&
            header[9] == 0x45.toByte() &&
            header[10] == 0x42.toByte() &&
            header[11] == 0x50.toByte()
        ) {
            return true
        }
        // ISO BMFF (HEIC/HEIF/AVIF): ....ftyp<brand>
        if (length >= 12 &&
            header[4] == 0x66.toByte() &&
            header[5] == 0x74.toByte() &&
            header[6] == 0x79.toByte() &&
            header[7] == 0x70.toByte()
        ) {
            val brand = String(header, 8, 4, Charsets.US_ASCII)
            return brand in ALLOWED_ISOBMFF_BRANDS
        }
        return false
    }

    /** Pure validator: rejects invalid, zero, or decompression-bomb pixel dimensions. */
    fun isWithinPixelBudget(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        if (width > MAX_SOURCE_DIMENSION || height > MAX_SOURCE_DIMENSION) return false
        return width.toLong() * height.toLong() <= MAX_SOURCE_PIXELS
    }

    /**
     * Computes the centered crop rectangle inside `(srcWidth, srcHeight)` matching
     * `(targetWidth : targetHeight)` aspect ratio so extreme-aspect panoramas or scrolling
     * screenshots only decode the visible center slice.
     */
    fun computeCenterCropRect(
        srcWidth: Int,
        srcHeight: Int,
        targetWidth: Int = TARGET_WIDTH,
        targetHeight: Int = TARGET_HEIGHT,
    ): CropBounds {
        if (srcWidth <= 0 || srcHeight <= 0 || targetWidth <= 0 || targetHeight <= 0) {
            return CropBounds(0, 0, srcWidth.coerceAtLeast(0), srcHeight.coerceAtLeast(0))
        }
        val srcRatio = srcWidth.toDouble() / srcHeight.toDouble()
        val dstRatio = targetWidth.toDouble() / targetHeight.toDouble()
        return if (srcRatio > dstRatio) {
            val cropW = (srcHeight * dstRatio).roundToInt().coerceIn(1, srcWidth)
            val left = (srcWidth - cropW) / 2
            CropBounds(left, 0, left + cropW, srcHeight)
        } else {
            val cropH = (srcWidth / dstRatio).roundToInt().coerceIn(1, srcHeight)
            val top = (srcHeight - cropH) / 2
            CropBounds(0, top, srcWidth, top + cropH)
        }
    }

    /**
     * Computes a safe power-of-2 BitmapFactory `inSampleSize` that fits requested dimensions
     * AND enforces upper bounds on maximum decoded dimension and decoded pixel count so
     * extreme aspect ratios (e.g. 12000x639 or 480x12000) never trigger a bitmap memory bomb.
     */
    fun computeSampleSize(
        srcWidth: Int,
        srcHeight: Int,
        reqWidth: Int = TARGET_WIDTH,
        reqHeight: Int = TARGET_HEIGHT,
    ): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || reqWidth <= 0 || reqHeight <= 0) return 1
        var sample = 1
        if (srcHeight > reqHeight || srcWidth > reqWidth) {
            val halfH = srcHeight / 2
            val halfW = srcWidth / 2
            while (halfH / sample >= reqHeight && halfW / sample >= reqWidth) {
                sample *= 2
            }
        }
        val maxDim = max(MAX_DECODED_DIMENSION, max(reqWidth, reqHeight))
        val maxPixels = max(MAX_DECODED_PIXELS, reqWidth.toLong() * reqHeight.toLong() * 2L)
        while (sample < MAX_SAMPLE_SIZE) {
            val decodedW = (srcWidth + sample - 1) / sample
            val decodedH = (srcHeight + sample - 1) / sample
            val decodedPixels = decodedW.toLong() * decodedH.toLong()
            if (decodedW <= maxDim && decodedH <= maxDim && decodedPixels <= maxPixels) break
            sample *= 2
        }
        return sample.coerceAtLeast(1)
    }

    /** Returns the verified canonical file inside app-private `filesDir/moods/`, or null if unsafe/missing. */
    fun resolveSafeFile(context: Context, fileName: String?): File? {
        if (!isValidCoverFileName(fileName)) return null
        val dir = File(context.filesDir, MOODS_DIR)
        val dirCanonical = runCatching { dir.canonicalPath }.getOrNull() ?: return null
        val candidate = File(dir, fileName!!)
        val candidateCanonical = runCatching { candidate.canonicalPath }.getOrNull() ?: return null
        if (!candidateCanonical.startsWith(dirCanonical + File.separator)) return null
        return candidate
    }

    /**
     * Synchronous Frame-0 fast-path lookup in the process-wide LRU cache.
     * Performs zero disk I/O and zero syscalls; safe to call directly from Compose `remember`.
     */
    fun getCachedCover(
        fileName: String?,
        reqWidth: Int = TARGET_WIDTH,
        reqHeight: Int = TARGET_HEIGHT,
    ): Bitmap? {
        if (!isValidCoverFileName(fileName)) return null
        val cached = coverCache.get(cacheKey(fileName!!, reqWidth, reqHeight))
        return cached?.takeIf { !it.isRecycled }
    }

    /**
     * Decodes a saved custom mood cover from cache or disk using opaque RGB_565 (2 B/px).
     * Skips the bounds-check pass when requesting >= 480x320 because all saved covers are 480x320.
     * Call from Dispatchers.IO on cache misses.
     */
    fun decodeSavedCover(
        context: Context,
        fileName: String?,
        reqWidth: Int = TARGET_WIDTH,
        reqHeight: Int = TARGET_HEIGHT,
    ): Bitmap? {
        if (!isValidCoverFileName(fileName)) return null
        val safeName = fileName!!
        val key = cacheKey(safeName, reqWidth, reqHeight)
        coverCache.get(key)?.takeIf { !it.isRecycled }?.let { return it }

        val file = resolveSafeFile(context, safeName) ?: return null
        if (!file.exists() || !file.isFile || file.length() > MAX_SAVED_COVER_BYTES) return null

        val decoded = runCatching {
            if (reqWidth >= TARGET_WIDTH && reqHeight >= TARGET_HEIGHT) {
                // Single-pass RGB_565 decode for canonical 480x320 saved WebP covers
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = 1
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                val bmp = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return@runCatching null
                if (!isWithinPixelBudget(bmp.width, bmp.height)) {
                    bmp.recycle()
                    return@runCatching null
                }
                bmp
            } else {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.absolutePath, bounds)
                if (!isWithinPixelBudget(bounds.outWidth, bounds.outHeight)) return@runCatching null
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, reqWidth, reqHeight)
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                BitmapFactory.decodeFile(file.absolutePath, opts)
            }
        }.getOrNull() ?: return null

        coverCache.put(key, decoded)
        return decoded
    }

    /** Synchronous Frame-0 fast-path lookup for downsampled preset cover picker thumbnails. */
    fun getCachedPresetThumbnail(resId: Int): Bitmap? =
        presetThumbCache.get("res:$resId")?.takeIf { !it.isRecycled }

    /**
     * Decodes and caches a downsampled (240x160 RGB_565, ~75 KiB) preset drawable thumbnail
     * off the Main Thread for SaveCustomMoodSheet's 74x54dp cover picker strip.
     */
    fun decodePresetThumbnail(context: Context, resId: Int): Bitmap? {
        val key = "res:$resId"
        presetThumbCache.get(key)?.takeIf { !it.isRecycled }?.let { return it }
        val appCtx = context.applicationContext ?: context
        val decoded = runCatching {
            val opts = BitmapFactory.Options().apply {
                inSampleSize = PRESET_THUMB_SAMPLE_SIZE
                inPreferredConfig = Bitmap.Config.RGB_565
                inScaled = false
            }
            BitmapFactory.decodeResource(appCtx.resources, resId, opts)
        }.getOrNull() ?: return null
        presetThumbCache.put(key, decoded)
        return decoded
    }

    /** Immediately removes all cached variants for a cover filename without touching disk. */
    fun evictFromCache(fileName: String?) {
        if (fileName.isNullOrBlank()) return
        val prefix = "$fileName:"
        coverCache.removeMatching { it == fileName || it.startsWith(prefix) }
    }

    /** Clears process-wide bitmap caches (useful for memory-trim callbacks and tests). */
    fun clearCaches() {
        coverCache.clear()
        presetThumbCache.clear()
    }

    fun deleteCover(context: Context, fileName: String?) {
        evictFromCache(fileName)
        val file = resolveSafeFile(context, fileName) ?: return
        runCatching { if (file.exists()) file.delete() }
    }

    /**
     * Evicts from memory cache immediately and deletes the cover file asynchronously on Dispatchers.IO.
     * Safe to invoke from Compose UI callbacks and `DisposableEffect.onDispose`.
     */
    fun deleteCoverAsync(context: Context, fileName: String?) {
        if (!isValidCoverFileName(fileName)) return
        evictFromCache(fileName)
        val appCtx = context.applicationContext ?: context
        ioScope.launch {
            deleteCover(appCtx, fileName)
        }
    }

    /**
     * Removes any orphaned `.webp` cover files or abandoned `.tmp`/`.part` import artifacts
     * inside `filesDir/moods/` that are not referenced by `activeFileNames` or in-flight imports.
     */
    fun pruneOrphans(context: Context, activeFileNames: Set<String>): Int {
        val dir = File(context.filesDir, MOODS_DIR)
        return pruneOrphansInDir(dir, activeFileNames)
    }

    internal fun pruneOrphansInDir(dir: File, activeFileNames: Set<String>): Int {
        if (!dir.exists() || !dir.isDirectory) return 0
        var pruned = 0
        dir.listFiles()?.forEach { child ->
            if (child.isFile && child.name !in activeFileNames && child.name !in inFlightFiles) {
                evictFromCache(child.name)
                if (runCatching { child.delete() }.getOrDefault(false)) {
                    pruned++
                }
            }
        }
        return pruned
    }

    /**
     * Imports a user-picked image URI into a sanitized, EXIF-stripped 480x320 WebP inside app storage.
     * Streams via a fixed 16 KB buffer directly into a bounded private temp file to avoid multi-MB
     * Java heap spikes, and region-decodes the center 3:2 slice to defeat extreme-aspect bitmap bombs.
     * Call from Dispatchers.IO.
     */
    fun importCover(context: Context, uri: Uri): ImportResult {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) {
            return ImportResult.Failure("Only gallery content URIs are allowed")
        }
        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        if (mime != null && !isAllowedMimeType(mime)) {
            return ImportResult.Failure("Unsupported image format")
        }

        val dir = File(context.filesDir, MOODS_DIR).apply { mkdirs() }
        val importToken = UUID.randomUUID().toString().replace("-", "").take(16)
        val stageFileName = "import_$importToken.part"
        val stageFile = File(dir, stageFileName)
        inFlightFiles.add(stageFileName)

        try {
            val streamResult = runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    streamBoundedToTempFile(input, stageFile, MAX_INPUT_BYTES)
                }
            }.getOrNull() ?: return ImportResult.Failure("Image is too large (max 20 MB) or unreadable")

            when (streamResult) {
                is StreamResult.Success -> Unit
                StreamResult.TooLarge -> return ImportResult.Failure("Image is too large (max 20 MB)")
                StreamResult.UnsupportedMagic -> return ImportResult.Failure("Unsupported image format")
                StreamResult.Empty, StreamResult.IoError ->
                    return ImportResult.Failure("Image is too large (max 20 MB) or unreadable")
            }

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(stageFile.absolutePath, bounds)
            if (!isWithinPixelBudget(bounds.outWidth, bounds.outHeight)) {
                return ImportResult.Failure("Image dimensions are invalid or too large")
            }
            // Double-check decoded raster MIME if ContentResolver didn't report one
            if (mime == null && !isAllowedMimeType(bounds.outMimeType)) {
                return ImportResult.Failure("Unsupported image format")
            }

            val cropBounds = computeCenterCropRect(bounds.outWidth, bounds.outHeight, TARGET_WIDTH, TARGET_HEIGHT)
            val decoded = decodeCenterRegion(stageFile, cropBounds)
                ?: decodeFallbackFullImage(stageFile, bounds.outWidth, bounds.outHeight)
                ?: return ImportResult.Failure("Could not decode image")

            val cropped = try {
                centerCropAndScale(decoded, TARGET_WIDTH, TARGET_HEIGHT)
            } finally {
                if (!decoded.isRecycled) decoded.recycle()
            }

            val safeName = "mood_${UUID.randomUUID().toString().replace("-", "").take(16)}.webp"
            val target = resolveSafeFile(context, safeName)
                ?: run {
                    cropped.recycle()
                    return ImportResult.Failure("Failed to allocate secure storage path")
                }
            val tmpName = "$safeName.tmp"
            val tmp = File(dir, tmpName)
            inFlightFiles.add(tmpName)
            inFlightFiles.add(safeName)

            var cachedOutput = false
            return try {
                FileOutputStream(tmp).use { fos ->
                    val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        Bitmap.CompressFormat.WEBP_LOSSY
                    } else {
                        @Suppress("DEPRECATION")
                        Bitmap.CompressFormat.WEBP
                    }
                    val ok = cropped.compress(format, 82, fos)
                    fos.flush()
                    if (!ok) {
                        tmp.delete()
                        return ImportResult.Failure("Failed to compress image")
                    }
                }
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                // Warm the LRU cache so preview & cards render on Frame 0 with zero disk read
                coverCache.put(cacheKey(safeName, TARGET_WIDTH, TARGET_HEIGHT), cropped)
                cachedOutput = true
                ImportResult.Success(safeName)
            } catch (_: Exception) {
                runCatching { tmp.delete() }
                ImportResult.Failure("Could not save image")
            } finally {
                inFlightFiles.remove(tmpName)
                inFlightFiles.remove(safeName)
                if (!cachedOutput && !cropped.isRecycled) {
                    cropped.recycle()
                }
            }
        } finally {
            inFlightFiles.remove(stageFileName)
            runCatching { if (stageFile.exists()) stageFile.delete() }
        }
    }

    /**
     * Streams `input` into `tempFile` using a fixed 16 KB buffer without allocating any growing
     * byte buffer on the Java heap. Verifies image magic bytes on the first chunk and aborts
     * immediately if the stream exceeds `maxBytes`.
     */
    internal fun streamBoundedToTempFile(
        input: InputStream,
        tempFile: File,
        maxBytes: Int = MAX_INPUT_BYTES,
    ): StreamResult {
        return try {
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            val header = ByteArray(MAGIC_HEADER_BYTES)
            var headerLen = 0
            var magicVerified = false
            var total = 0L
            var failure: StreamResult? = null

            FileOutputStream(tempFile).use { fos ->
                while (true) {
                    val n = input.read(buffer)
                    if (n <= 0) break

                    if (headerLen < MAGIC_HEADER_BYTES) {
                        val toCopy = min(n, MAGIC_HEADER_BYTES - headerLen)
                        System.arraycopy(buffer, 0, header, headerLen, toCopy)
                        headerLen += toCopy
                        if (!magicVerified && headerLen >= MIN_MAGIC_BYTES) {
                            if (!hasAllowedImageMagic(header, headerLen)) {
                                failure = StreamResult.UnsupportedMagic
                                break
                            }
                            magicVerified = true
                        }
                    }

                    total += n
                    if (total > maxBytes) {
                        failure = StreamResult.TooLarge
                        break
                    }

                    fos.write(buffer, 0, n)
                }
                if (failure == null) {
                    fos.flush()
                }
            }

            if (failure != null) {
                runCatching { tempFile.delete() }
                return failure!!
            }
            if (total == 0L) {
                runCatching { tempFile.delete() }
                return StreamResult.Empty
            }
            if (!magicVerified && !hasAllowedImageMagic(header, headerLen)) {
                runCatching { tempFile.delete() }
                return StreamResult.UnsupportedMagic
            }
            StreamResult.Success(total)
        } catch (_: Exception) {
            runCatching { tempFile.delete() }
            StreamResult.IoError
        }
    }

    private fun decodeCenterRegion(file: File, crop: CropBounds): Bitmap? {
        if (crop.width <= 0 || crop.height <= 0) return null
        var decoder: BitmapRegionDecoder? = null
        return try {
            decoder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                BitmapRegionDecoder.newInstance(file.absolutePath)
            } else {
                @Suppress("DEPRECATION")
                BitmapRegionDecoder.newInstance(file.absolutePath, false)
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = computeSampleSize(crop.width, crop.height, TARGET_WIDTH, TARGET_HEIGHT)
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            decoder?.decodeRegion(crop.toAndroidRect(), opts)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { decoder?.recycle() }
        }
    }

    private fun decodeFallbackFullImage(file: File, srcWidth: Int, srcHeight: Int): Bitmap? {
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = computeSampleSize(srcWidth, srcHeight, TARGET_WIDTH, TARGET_HEIGHT)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return runCatching { BitmapFactory.decodeFile(file.absolutePath, decodeOpts) }.getOrNull()
    }

    private fun centerCropAndScale(src: Bitmap, targetW: Int, targetH: Int): Bitmap {
        val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.RGB_565)
        val canvas = Canvas(out)
        canvas.drawColor(OPAQUE_BACKDROP_COLOR)
        val crop = computeCenterCropRect(src.width, src.height, targetW, targetH)
        val scaleX = targetW.toFloat() / crop.width.coerceAtLeast(1)
        val scaleY = targetH.toFloat() / crop.height.coerceAtLeast(1)
        val scale = max(scaleX, scaleY)
        val matrix = Matrix().apply {
            postTranslate(-crop.left.toFloat(), -crop.top.toFloat())
            postScale(scale, scale)
        }
        canvas.drawBitmap(src, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG))
        return out
    }
}
