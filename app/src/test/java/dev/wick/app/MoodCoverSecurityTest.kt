package dev.wick.app

import dev.wick.app.data.MoodCoverStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MoodCoverSecurityTest {

    @Test
    fun coverFileNameValidatorBlocksTraversalAndUnsafeNames() {
        assertTrue(MoodCoverStore.isValidCoverFileName("mood_a1b2c3d4e5f67890.webp"))
        assertTrue(MoodCoverStore.isValidCoverFileName("custom-123_abc.webp"))

        assertFalse(MoodCoverStore.isValidCoverFileName(null))
        assertFalse(MoodCoverStore.isValidCoverFileName(""))
        assertFalse(MoodCoverStore.isValidCoverFileName("../secret.webp"))
        assertFalse(MoodCoverStore.isValidCoverFileName("subdir/mood.webp"))
        assertFalse(MoodCoverStore.isValidCoverFileName("..\\secret.webp"))
        assertFalse(MoodCoverStore.isValidCoverFileName("/etc/passwd"))
        assertFalse(MoodCoverStore.isValidCoverFileName("mood.png"))
        assertFalse(MoodCoverStore.isValidCoverFileName("mood.svg"))
        assertFalse(MoodCoverStore.isValidCoverFileName("mood\u0000.webp"))
        assertFalse(MoodCoverStore.isValidCoverFileName("a".repeat(80) + ".webp"))
    }

    @Test
    fun mimeAllowlistPermitsSafeRastersAndBlocksSvgAndNonImages() {
        assertTrue(MoodCoverStore.isAllowedMimeType("image/jpeg"))
        assertTrue(MoodCoverStore.isAllowedMimeType("image/png"))
        assertTrue(MoodCoverStore.isAllowedMimeType("image/webp"))
        assertTrue(MoodCoverStore.isAllowedMimeType("IMAGE/HEIC"))
        assertTrue(MoodCoverStore.isAllowedMimeType("image/avif"))

        assertFalse(MoodCoverStore.isAllowedMimeType("image/svg+xml"))
        assertFalse(MoodCoverStore.isAllowedMimeType("text/html"))
        assertFalse(MoodCoverStore.isAllowedMimeType("application/pdf"))
        assertFalse(MoodCoverStore.isAllowedMimeType(""))
        assertFalse(MoodCoverStore.isAllowedMimeType(null))
    }

    @Test
    fun pixelBudgetRejectsDecompressionBombsAndZeroDimensions() {
        assertTrue(MoodCoverStore.isWithinPixelBudget(4000, 3000))
        assertTrue(MoodCoverStore.isWithinPixelBudget(8000, 6000))
        assertFalse(MoodCoverStore.isWithinPixelBudget(0, 100))
        assertFalse(MoodCoverStore.isWithinPixelBudget(-10, 100))
        assertFalse(MoodCoverStore.isWithinPixelBudget(15_000, 15_000))
        assertFalse(MoodCoverStore.isWithinPixelBudget(12_001, 100))
        assertFalse(MoodCoverStore.isWithinPixelBudget(9000, 9000)) // 81 MP > 64 MP cap
    }

    @Test
    fun computeSampleSizeDownsamplesLargeImagesByPowerOfTwo() {
        assertEquals(1, MoodCoverStore.computeSampleSize(480, 320))
        assertEquals(2, MoodCoverStore.computeSampleSize(1920, 1080))
        assertEquals(8, MoodCoverStore.computeSampleSize(4000, 3000))
    }

    @Test
    fun magicByteSnifferAcceptsSafeRastersAndRejectsScriptsAndContainers() {
        // Valid raster magic headers
        assertTrue(MoodCoverStore.hasAllowedImageMagic(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertTrue(
            MoodCoverStore.hasAllowedImageMagic(
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D),
            ),
        )
        assertTrue(MoodCoverStore.hasAllowedImageMagic("RIFF\u0024\u0000\u0000\u0000WEBP".toByteArray(Charsets.ISO_8859_1)))
        assertTrue(MoodCoverStore.hasAllowedImageMagic("\u0000\u0000\u0000\u0018ftypheic".toByteArray(Charsets.ISO_8859_1)))
        assertTrue(MoodCoverStore.hasAllowedImageMagic("\u0000\u0000\u0000\u0018ftypavif".toByteArray(Charsets.ISO_8859_1)))
        assertTrue(MoodCoverStore.hasAllowedImageMagic("\u0000\u0000\u0000\u0018ftypmif1".toByteArray(Charsets.ISO_8859_1)))

        // Rejected formats: SVG, XML, HTML, PDF, ZIP/APK, MP4 video, empty/short
        assertFalse(MoodCoverStore.hasAllowedImageMagic("<svg xmlns=\"http://www.w3.org/2000/svg\">".toByteArray()))
        assertFalse(MoodCoverStore.hasAllowedImageMagic("<?xml version=\"1.0\"?>".toByteArray()))
        assertFalse(MoodCoverStore.hasAllowedImageMagic("<!DOCTYPE html><html>".toByteArray()))
        assertFalse(MoodCoverStore.hasAllowedImageMagic("%PDF-1.7\n1 0 obj".toByteArray()))
        assertFalse(MoodCoverStore.hasAllowedImageMagic("PK\u0003\u0004\u0014\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1)))
        assertFalse(MoodCoverStore.hasAllowedImageMagic("\u0000\u0000\u0000\u0018ftypmp42".toByteArray(Charsets.ISO_8859_1)))
        assertFalse(MoodCoverStore.hasAllowedImageMagic(byteArrayOf()))
        assertFalse(MoodCoverStore.hasAllowedImageMagic(byteArrayOf(0xFF.toByte(), 0xD8.toByte())))
    }

    @Test
    fun extremeAspectRatiosAreBoundedBySampleSizeAndCenterCrop() {
        val wideCrop = MoodCoverStore.computeCenterCropRect(12_000, 639)
        assertEquals(639, wideCrop.height)
        assertEquals(959, wideCrop.width)
        assertTrue(MoodCoverStore.computeSampleSize(wideCrop.width, wideCrop.height) >= 2)
        // Even without region decoder (fallback), full-image sample size must prevent OOM
        assertTrue(MoodCoverStore.computeSampleSize(12_000, 639) >= 8)

        val tallCrop = MoodCoverStore.computeCenterCropRect(480, 12_000)
        assertEquals(480, tallCrop.width)
        assertEquals(320, tallCrop.height)
        assertEquals(1, MoodCoverStore.computeSampleSize(tallCrop.width, tallCrop.height))
        assertTrue(MoodCoverStore.computeSampleSize(480, 12_000) >= 8)
    }
}
