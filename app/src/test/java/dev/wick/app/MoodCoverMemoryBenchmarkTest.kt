package dev.wick.app

import com.sun.management.ThreadMXBean
import dev.wick.app.data.MoodCoverStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.lang.management.ManagementFactory
import kotlin.math.min

/**
 * Reproducible Before vs After memory & latency benchmark suite for PR #4
 * (10WH: streaming MoodCoverStore import, extreme-aspect region crop, bounded RGB_565 LRU cache,
 * preset thumbnail downsampling, and orphan pruning).
 */
class MoodCoverMemoryBenchmarkTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val threadMxBean: ThreadMXBean =
        ManagementFactory.getThreadMXBean() as ThreadMXBean

    /**
     * Zero-allocation synthetic stream emitting a valid header followed by deterministic payload
     * bytes so `ThreadMXBean.getCurrentThreadAllocatedBytes()` measures ONLY the consumer's heap.
     */
    private class CountingHeaderInputStream(
        private val header: ByteArray,
        private val totalSizeBytes: Long,
    ) : InputStream() {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            if (bytesRead >= totalSizeBytes) return -1
            val b = if (bytesRead < header.size) header[bytesRead.toInt()].toInt() and 0xFF else 0x5A
            bytesRead++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (bytesRead >= totalSizeBytes) return -1
            val remaining = totalSizeBytes - bytesRead
            val count = min(len.toLong(), remaining).toInt()
            var copied = 0
            if (bytesRead < header.size) {
                val hOff = bytesRead.toInt()
                val hCopy = min(count, header.size - hOff)
                System.arraycopy(header, hOff, b, off, hCopy)
                copied += hCopy
            }
            if (copied < count) {
                b.fill(0x5A, off + copied, off + count)
            }
            bytesRead += count
            return count
        }
    }

    /** Exact pre-PR#4 legacy readBoundedBytes implementation for apples-to-apples heap measurement. */
    private fun legacyReadBoundedBytes(input: InputStream, maxBytes: Int = MoodCoverStore.MAX_INPUT_BYTES): ByteArray? {
        val buffer = ByteArray(16 * 1024)
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val n = input.read(buffer)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buffer, 0, n)
        }
        return if (total == 0) null else out.toByteArray()
    }

    /** Exact pre-PR#4 legacy computeSampleSize (vulnerable to && extreme-aspect bypass). */
    private fun legacyComputeSampleSize(
        srcWidth: Int,
        srcHeight: Int,
        reqWidth: Int = MoodCoverStore.TARGET_WIDTH,
        reqHeight: Int = MoodCoverStore.TARGET_HEIGHT,
    ): Int {
        var sample = 1
        if (srcHeight > reqHeight || srcWidth > reqWidth) {
            val halfH = srcHeight / 2
            val halfW = srcWidth / 2
            while (halfH / sample >= reqHeight && halfW / sample >= reqWidth) {
                sample *= 2
            }
        }
        return sample.coerceAtLeast(1)
    }

    private inline fun measureAllocatedBytes(block: () -> Unit): Long {
        val tid = Thread.currentThread().threadId()
        val before = threadMxBean.getThreadAllocatedBytes(tid)
        block()
        val after = threadMxBean.getThreadAllocatedBytes(tid)
        return (after - before).coerceAtLeast(0L)
    }

    private fun jpegHeader(): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
        0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01, 0x01, 0x00, 0x00, 0x01,
    )

    @Test
    fun benchmarkNormalAndLargePhotoImportStreamHeapAllocation() {
        // Warm up JIT & FileOutputStream paths on small streams
        repeat(2) {
            val warmFile = tempFolder.newFile("warm_$it.part")
            legacyReadBoundedBytes(CountingHeaderInputStream(jpegHeader(), 64 * 1024L))
            MoodCoverStore.streamBoundedToTempFile(
                CountingHeaderInputStream(jpegHeader(), 64 * 1024L),
                warmFile,
            )
            warmFile.delete()
        }

        // Scenario 1: Normal 5 MB gallery photo
        val normalSize = 5 * 1024 * 1024L
        var legacyNormalResult: ByteArray? = null
        val beforeNormalAlloc = measureAllocatedBytes {
            legacyNormalResult = legacyReadBoundedBytes(CountingHeaderInputStream(jpegHeader(), normalSize))
        }
        assertEquals(normalSize.toInt(), legacyNormalResult?.size)
        legacyNormalResult = null

        val normalStage = File(tempFolder.root, "normal_5mb.part")
        var afterNormalRes: MoodCoverStore.StreamResult? = null
        val afterNormalAlloc = measureAllocatedBytes {
            afterNormalRes = MoodCoverStore.streamBoundedToTempFile(
                CountingHeaderInputStream(jpegHeader(), normalSize),
                normalStage,
            )
        }
        assertEquals(MoodCoverStore.StreamResult.Success(normalSize), afterNormalRes)
        assertEquals(normalSize, normalStage.length())
        normalStage.delete()

        // Scenario 2: Large 19 MB gallery photo
        val largeSize = 19 * 1024 * 1024L
        var legacyLargeResult: ByteArray? = null
        val beforeLargeAlloc = measureAllocatedBytes {
            legacyLargeResult = legacyReadBoundedBytes(CountingHeaderInputStream(jpegHeader(), largeSize))
        }
        assertEquals(largeSize.toInt(), legacyLargeResult?.size)
        legacyLargeResult = null

        val largeStage = File(tempFolder.root, "large_19mb.part")
        var afterLargeRes: MoodCoverStore.StreamResult? = null
        val afterLargeAlloc = measureAllocatedBytes {
            afterLargeRes = MoodCoverStore.streamBoundedToTempFile(
                CountingHeaderInputStream(jpegHeader(), largeSize),
                largeStage,
            )
        }
        assertEquals(MoodCoverStore.StreamResult.Success(largeSize), afterLargeRes)
        assertEquals(largeSize, largeStage.length())
        largeStage.delete()

        val normalReduction = beforeNormalAlloc.toDouble() / afterNormalAlloc.coerceAtLeast(1L)
        val largeReduction = beforeLargeAlloc.toDouble() / afterLargeAlloc.coerceAtLeast(1L)

        println(
            "[BENCHMARK][ImportStream 5MB]  Before=${beforeNormalAlloc / (1024.0 * 1024.0)} MiB " +
                "($beforeNormalAlloc B) -> After=${afterNormalAlloc / 1024.0} KiB ($afterNormalAlloc B) | " +
                "Reduction=${"%.1f".format(normalReduction)}x",
        )
        println(
            "[BENCHMARK][ImportStream 19MB] Before=${beforeLargeAlloc / (1024.0 * 1024.0)} MiB " +
                "($beforeLargeAlloc B) -> After=${afterLargeAlloc / 1024.0} KiB ($afterLargeAlloc B) | " +
                "Reduction=${"%.1f".format(largeReduction)}x",
        )

        // Strict assertions: constant ~16-32 KB heap regardless of photo size
        assertTrue("5 MB stream alloc should be <= 64 KiB, was $afterNormalAlloc B", afterNormalAlloc <= 64 * 1024L)
        assertTrue("19 MB stream alloc should be <= 64 KiB, was $afterLargeAlloc B", afterLargeAlloc <= 64 * 1024L)
        assertTrue("5 MB reduction expected >= 250x, was ${normalReduction}x", normalReduction >= 250.0)
        assertTrue("19 MB reduction expected >= 1500x, was ${largeReduction}x", largeReduction >= 1500.0)
    }

    @Test
    fun benchmarkOversizedAndNonImageStreamsRejectedEarlyWithConstantHeap() {
        // 50 MB oversized stream must abort right past 20 MB with constant ~16-32 KB heap and delete temp file
        val oversizedStream = CountingHeaderInputStream(jpegHeader(), 50L * 1024 * 1024)
        val oversizedFile = File(tempFolder.root, "oversized_50mb.part")
        var oversizedResult: MoodCoverStore.StreamResult? = null
        val oversizedAlloc = measureAllocatedBytes {
            oversizedResult = MoodCoverStore.streamBoundedToTempFile(oversizedStream, oversizedFile)
        }
        assertEquals(MoodCoverStore.StreamResult.TooLarge, oversizedResult)
        assertFalse("Oversized temp file must be deleted on rejection", oversizedFile.exists())
        assertTrue(
            "Stream must abort immediately at 20 MB cap, read ${oversizedStream.bytesRead} B",
            oversizedStream.bytesRead <= MoodCoverStore.MAX_INPUT_BYTES.toLong() + MoodCoverStore.STREAM_BUFFER_BYTES,
        )
        assertTrue("Oversized rejection alloc must stay <= 64 KiB, was $oversizedAlloc B", oversizedAlloc <= 64 * 1024L)

        // 10 MB disguised SVG stream must abort on chunk #1 (<= 16 KB) without writing megabytes
        val svgStream = CountingHeaderInputStream(
            "<svg xmlns=\"http://www.w3.org/2000/svg\"><rect width=\"100\"/></svg>".toByteArray(),
            10L * 1024 * 1024,
        )
        val svgFile = File(tempFolder.root, "evil_svg.part")
        val svgResult = MoodCoverStore.streamBoundedToTempFile(svgStream, svgFile)
        assertEquals(MoodCoverStore.StreamResult.UnsupportedMagic, svgResult)
        assertFalse("Rejected SVG temp file must be deleted", svgFile.exists())
        assertTrue(
            "SVG stream must abort on first chunk (<= 16 KB), read ${svgStream.bytesRead} B",
            svgStream.bytesRead <= MoodCoverStore.STREAM_BUFFER_BYTES.toLong(),
        )

        println(
            "[BENCHMARK][BoundedAbort] 50MB stream aborted at ${oversizedStream.bytesRead / (1024.0 * 1024.0)} MiB " +
                "with ${oversizedAlloc / 1024.0} KiB heap; 10MB SVG aborted at ${svgStream.bytesRead} B",
        )
    }

    @Test
    fun benchmarkExtremeAspectRatioBitmapRamReduction() {
        data class Case(val label: String, val width: Int, val height: Int)
        val cases = listOf(
            Case("12000x639 wide panorama", 12_000, 639),
            Case("480x12000 tall banner", 480, 12_000),
            Case("1080x11000 scrolling screenshot", 1_080, 11_000),
        )

        val beforeOutputBytes = MoodCoverStore.TARGET_WIDTH * MoodCoverStore.TARGET_HEIGHT * 4L // ARGB_8888 = 600 KiB
        val afterOutputBytes = MoodCoverStore.TARGET_WIDTH * MoodCoverStore.TARGET_HEIGHT * 2L // RGB_565 = 300 KiB

        cases.forEach { c ->
            // Before: legacy sample size + full image ARGB_8888 decode
            val oldSample = legacyComputeSampleSize(c.width, c.height)
            val oldW = (c.width + oldSample - 1) / oldSample
            val oldH = (c.height + oldSample - 1) / oldSample
            val beforeDecodeBytes = oldW.toLong() * oldH.toLong() * 4L
            val beforePeakBytes = beforeDecodeBytes + beforeOutputBytes

            // After (primary): center-crop 3:2 rect + BitmapRegionDecoder + computeSampleSize + RGB_565
            val crop = MoodCoverStore.computeCenterCropRect(c.width, c.height)
            val regionSample = MoodCoverStore.computeSampleSize(crop.width, crop.height)
            val regionW = (crop.width + regionSample - 1) / regionSample
            val regionH = (crop.height + regionSample - 1) / regionSample
            val afterRegionDecodeBytes = regionW.toLong() * regionH.toLong() * 2L
            val afterRegionPeakBytes = afterRegionDecodeBytes + afterOutputBytes

            // After (fallback when BitmapRegionDecoder unsupported): capped computeSampleSize + RGB_565
            val fallbackSample = MoodCoverStore.computeSampleSize(c.width, c.height)
            val fbW = (c.width + fallbackSample - 1) / fallbackSample
            val fbH = (c.height + fallbackSample - 1) / fallbackSample
            val afterFallbackDecodeBytes = fbW.toLong() * fbH.toLong() * 2L

            val decodeReduction = beforeDecodeBytes.toDouble() / afterRegionDecodeBytes
            val peakReduction = beforePeakBytes.toDouble() / afterRegionPeakBytes

            println(
                "[BENCHMARK][Aspect ${c.label}] " +
                    "Before decode=${"%.2f".format(beforeDecodeBytes / 1_048_576.0)} MiB " +
                    "(peak=${"%.2f".format(beforePeakBytes / 1_048_576.0)} MiB, sample=$oldSample) -> " +
                    "After region=${"%.3f".format(afterRegionDecodeBytes / 1_048_576.0)} MiB " +
                    "(crop=${crop.width}x${crop.height}, sample=$regionSample, decoded=${regionW}x${regionH}, " +
                    "peak=${"%.3f".format(afterRegionPeakBytes / 1_048_576.0)} MiB) | " +
                    "Fallback=${"%.3f".format(afterFallbackDecodeBytes / 1_048_576.0)} MiB (sample=$fallbackSample) | " +
                    "Reduction=${"%.1f".format(decodeReduction)}x decode / ${"%.1f".format(peakReduction)}x peak",
            )

            // Every extreme-aspect decoded bitmap must stay strictly <= 0.60 MiB
            val maxAllowedBytes = (0.60 * 1_048_576.0).toLong()
            assertTrue(
                "${c.label} region decode ${afterRegionDecodeBytes / 1_048_576.0} MiB exceeded 0.60 MiB",
                afterRegionDecodeBytes <= maxAllowedBytes,
            )
            assertTrue(
                "${c.label} fallback decode ${afterFallbackDecodeBytes / 1_048_576.0} MiB exceeded 0.60 MiB",
                afterFallbackDecodeBytes <= maxAllowedBytes,
            )
            // Verify crop stays strictly inside source bounds
            assertTrue(crop.left >= 0 && crop.top >= 0 && crop.right <= c.width && crop.bottom <= c.height)
        }
    }

    @Test
    fun benchmarkHugeAccountFiftyMoodsFiveTabSwitchesCachePerformance() {
        val moodsDir = tempFolder.newFolder("moods")
        val presetAssets = File("src/main/res/drawable-nodpi")
            .listFiles { f -> f.name.startsWith("bg_preset_") && f.name.endsWith(".webp") }
            ?.sortedBy { it.name }
            .orEmpty()

        // Create 50 realistic WebP cover files on disk
        val moodFiles = (0 until 50).map { idx ->
            val name = "mood_%016x.webp".format(idx + 1)
            val dest = File(moodsDir, name)
            if (presetAssets.isNotEmpty()) {
                presetAssets[idx % presetAssets.size].copyTo(dest, overwrite = true)
            } else {
                dest.writeBytes(ByteArray(16 * 1024) { (it and 0xFF).toByte() })
            }
            name
        }

        val argbFrameBytes = MoodCoverStore.TARGET_WIDTH * MoodCoverStore.TARGET_HEIGHT * 4 // 600 KiB
        val rgb565FrameBytes = MoodCoverStore.TARGET_WIDTH * MoodCoverStore.TARGET_HEIGHT * 2 // 300 KiB

        // Uncached disk read helper reproducing pre-PR#4 (2x canonicalPath + 2x file reads + ARGB_8888 alloc)
        var uncachedDiskReads = 0
        var uncachedCanonicalCalls = 0
        fun uncachedLookup(fileName: String): ByteArray {
            val dirCanon = moodsDir.canonicalPath
            uncachedCanonicalCalls++
            val candidate = File(moodsDir, fileName)
            val candCanon = candidate.canonicalPath
            uncachedCanonicalCalls++
            check(candCanon.startsWith(dirCanon + File.separator))
            check(candidate.exists() && candidate.isFile && candidate.length() <= 2 * 1024 * 1024)
            // Pass 1: bounds decode read; Pass 2: pixel decode read
            candidate.readBytes()
            uncachedDiskReads++
            candidate.readBytes()
            uncachedDiskReads++
            return ByteArray(argbFrameBytes)
        }

        // Cached lookup using MoodCoverStore's real BoundedByteLruCache + single-pass RGB_565 on miss
        val cache = MoodCoverStore.BoundedByteLruCache<ByteArray>(
            maxBytes = MoodCoverStore.coverCacheBudgetBytes,
            sizeOfValue = { it.size },
        )
        var cachedDiskReads = 0
        var cachedCanonicalCalls = 0
        fun cachedLookup(fileName: String): ByteArray {
            val key = MoodCoverStore.cacheKey(fileName)
            cache.get(key)?.let { return it }
            val dirCanon = moodsDir.canonicalPath
            cachedCanonicalCalls++
            val candidate = File(moodsDir, fileName)
            val candCanon = candidate.canonicalPath
            cachedCanonicalCalls++
            check(candCanon.startsWith(dirCanon + File.separator))
            check(candidate.exists() && candidate.isFile && candidate.length() <= 2 * 1024 * 1024)
            // Single-pass RGB_565 decode on cold miss
            candidate.readBytes()
            cachedDiskReads++
            val decoded = ByteArray(rgb565FrameBytes)
            cache.put(key, decoded)
            return decoded
        }

        // Warm up JIT & OS paths on a scratch pass before timing steady-state behavior
        val warmupCache = MoodCoverStore.BoundedByteLruCache<ByteArray>(
            maxBytes = MoodCoverStore.coverCacheBudgetBytes,
            sizeOfValue = { it.size },
        )
        repeat(500) { i ->
            val key = MoodCoverStore.cacheKey(moodFiles[i % moodFiles.size])
            if (warmupCache.get(key) == null) {
                warmupCache.put(key, ByteArray(16))
            }
        }
        repeat(10) { i ->
            File(moodsDir, moodFiles[i]).canonicalPath
            File(moodsDir, moodFiles[i]).readBytes()
        }

        // BEFORE: 5 tab switches x 50 moods = 250 uncached lookups
        val beforeStartNs = System.nanoTime()
        var beforeRepeatStartNs = 0L
        repeat(5) { tabSwitch ->
            if (tabSwitch == 1) beforeRepeatStartNs = System.nanoTime()
            moodFiles.forEach { name ->
                assertEquals(argbFrameBytes, uncachedLookup(name).size)
            }
        }
        val beforeEndNs = System.nanoTime()
        val beforeTotalMs = (beforeEndNs - beforeStartNs) / 1_000_000.0
        val beforeRepeatMs = (beforeEndNs - beforeRepeatStartNs) / 1_000_000.0

        // AFTER: 5 tab switches x 50 moods = 250 cached lookups (50 cold + 200 warm hits)
        val afterStartNs = System.nanoTime()
        var afterRepeatStartNs = 0L
        var diskReadsDuringRepeat = 0
        repeat(5) { tabSwitch ->
            if (tabSwitch == 1) {
                afterRepeatStartNs = System.nanoTime()
                diskReadsDuringRepeat = cachedDiskReads
            }
            moodFiles.forEach { name ->
                assertEquals(rgb565FrameBytes, cachedLookup(name).size)
            }
        }
        val afterEndNs = System.nanoTime()
        diskReadsDuringRepeat = cachedDiskReads - diskReadsDuringRepeat
        val afterTotalMs = (afterEndNs - afterStartNs) / 1_000_000.0
        val afterRepeatMs = (afterEndNs - afterRepeatStartNs) / 1_000_000.0

        val stats = cache.stats()
        val repeatSpeedup = beforeRepeatMs / afterRepeatMs.coerceAtLeast(0.0001)
        val totalSpeedup = beforeTotalMs / afterTotalMs.coerceAtLeast(0.0001)

        println(
            "[BENCHMARK][50 Moods x 5 Switches] " +
                "Before: total=${"%.2f".format(beforeTotalMs)}ms, repeat4=${"%.2f".format(beforeRepeatMs)}ms, " +
                "diskPasses=$uncachedDiskReads, canonicalCalls=$uncachedCanonicalCalls, liveRAM=29.30 MiB | " +
                "After: total=${"%.2f".format(afterTotalMs)}ms, repeat4=${"%.4f".format(afterRepeatMs)}ms, " +
                "diskPasses=$cachedDiskReads (repeat=$diskReadsDuringRepeat), canonicalCalls=$cachedCanonicalCalls, " +
                "liveRAM=${"%.2f".format(stats.sizeBytes / 1_048_576.0)} MiB, " +
                "hits=${stats.hits}/${stats.totalLookups} (${"%.1f".format(stats.hitRate * 100)}%) | " +
                "RepeatSpeedup=${"%.1f".format(repeatSpeedup)}x, TotalSpeedup=${"%.1f".format(totalSpeedup)}x",
        )

        assertEquals(500, uncachedDiskReads)
        assertEquals(50, cachedDiskReads)
        assertEquals(0, diskReadsDuringRepeat)
        assertEquals(200L, stats.hits)
        assertEquals(50L, stats.misses)
        assertEquals(0.80, stats.hitRate, 0.0001)
        assertTrue("Expected repeat switches speedup >= 144x, got ${repeatSpeedup}x", repeatSpeedup >= 144.0)

        // Verify cache eviction removes both default-sized and custom-sized keys
        val evictedFile = moodFiles.first()
        cache.put(MoodCoverStore.cacheKey(evictedFile, 240, 160), ByteArray(76_800))
        val removedEntries = cache.removeMatching { it == evictedFile || it.startsWith("$evictedFile:") }
        assertEquals(2, removedEntries)

        // Verify strict bounded memory cap on 6 MiB low-RAM budget (20 x 300 KiB fits; 30 evicted)
        val sixMibCap = 6 * 1024 * 1024
        val lowRamCache = MoodCoverStore.BoundedByteLruCache<Int>(
            maxBytes = sixMibCap,
            sizeOfValue = { it },
        )
        moodFiles.forEach { name ->
            lowRamCache.put(MoodCoverStore.cacheKey(name), rgb565FrameBytes)
            assertTrue(
                "Cache exceeded 6 MiB cap: ${lowRamCache.sizeBytes()} > $sixMibCap",
                lowRamCache.sizeBytes() <= sixMibCap,
            )
        }
        val lowRamStats = lowRamCache.stats()
        assertEquals(20, lowRamStats.entryCount)
        assertEquals(30L, lowRamStats.evictions)
        assertNotNull("Most-recently-used cover must remain cached", lowRamCache.get(MoodCoverStore.cacheKey(moodFiles.last())))
    }

    @Test
    fun benchmarkPresetPickerThumbnailMemoryReduction() {
        val presetCount = 16
        val fullArgbBytes = presetCount * MoodCoverStore.TARGET_WIDTH * MoodCoverStore.TARGET_HEIGHT * 4L
        val thumbW = MoodCoverStore.TARGET_WIDTH / MoodCoverStore.PRESET_THUMB_SAMPLE_SIZE
        val thumbH = MoodCoverStore.TARGET_HEIGHT / MoodCoverStore.PRESET_THUMB_SAMPLE_SIZE
        val thumbRgb565Bytes = presetCount * thumbW * thumbH * 2L
        val reduction = fullArgbBytes.toDouble() / thumbRgb565Bytes.toDouble()

        println(
            "[BENCHMARK][PresetStrip 16x] Before=${"%.2f".format(fullArgbBytes / 1_048_576.0)} MiB " +
                "(480x320 ARGB_8888) -> After=${"%.2f".format(thumbRgb565Bytes / 1_048_576.0)} MiB " +
                "(${thumbW}x${thumbH} RGB_565) | Reduction=${"%.1f".format(reduction)}x",
        )

        assertEquals(8.0, reduction, 0.001)
        assertTrue(thumbRgb565Bytes <= 2 * 1024 * 1024L)
    }

    @Test
    fun orphanPruningDeletesLeakedFilesAndPreservesActiveCovers() {
        val moodsDir = tempFolder.newFolder("moods_orphan_test")
        val activeNames = setOf(
            "mood_1111111111111111.webp",
            "mood_2222222222222222.webp",
            "mood_3333333333333333.webp",
        )
        val orphanNames = listOf(
            "mood_aaaaaaaaaaaaaaaa.webp",
            "mood_bbbbbbbbbbbbbbbb.webp",
            "mood_cccccccccccccccc.webp",
            "mood_dddddddddddddddd.webp.tmp",
            "import_eeeeeeeeeeeeeeee.part",
        )

        (activeNames + orphanNames).forEach { name ->
            File(moodsDir, name).writeBytes(byteArrayOf(1, 2, 3, 4))
        }

        val pruned = MoodCoverStore.pruneOrphansInDir(moodsDir, activeNames)
        assertEquals(orphanNames.size, pruned)

        activeNames.forEach { name ->
            assertTrue("Active cover $name must be preserved", File(moodsDir, name).exists())
        }
        orphanNames.forEach { name ->
            assertFalse("Orphan file $name must be deleted", File(moodsDir, name).exists())
        }
    }
}
