package com.neostream.app.engine

import com.neostream.app.model.VideoZoomMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoZoomTransformTest {

    @Test
    fun s20FeLandscapeFitFillCinemaCropsKeepUniformAspectAndHwScaler() {
        val frameW = 1600
        val frameH = 720
        val viewW = 2400
        val viewH = 1080

        val fit = VideoZoomTransform.computeSourceCrop(VideoZoomMode.FIT, frameW, frameH, viewW, viewH)
        assertEquals(VideoZoomTransform.CropRect(0, 0, 1600, 720), fit)
        assertTrue(VideoZoomTransform.canUseHardwareScaler(fit, viewW, viewH))

        val fill = VideoZoomTransform.computeSourceCrop(VideoZoomMode.FILL, frameW, frameH, viewW, viewH)
        assertEquals(1280, fill.width)
        assertEquals(576, fill.height)
        assertEquals(160, fill.left)
        assertEquals(72, fill.top)
        assertTrue(VideoZoomTransform.canUseHardwareScaler(fill, viewW, viewH))

        val cinema = VideoZoomTransform.computeSourceCrop(VideoZoomMode.CINEMA, frameW, frameH, viewW, viewH)
        assertEquals(1190, cinema.width)
        assertEquals(536, cinema.height)
        assertEquals(205, cinema.left)
        assertEquals(92, cinema.top)
        assertTrue(VideoZoomTransform.canUseHardwareScaler(cinema, viewW, viewH))
        assertTrue(cinema.width < fill.width && cinema.height < fill.height)
    }

    @Test
    fun portraitFramebufferNeverCrops() {
        assertEquals(1.0f, VideoZoomTransform.resolveZoomFactor(VideoZoomMode.FILL, 720, 1600), 0.0001f)
        assertEquals(1.0f, VideoZoomTransform.resolveZoomFactor(VideoZoomMode.CINEMA, 720, 1600), 0.0001f)
        val crop = VideoZoomTransform.computeSourceCrop(VideoZoomMode.CINEMA, 720, 1600, 1080, 2400)
        assertEquals(VideoZoomTransform.CropRect(0, 0, 720, 1600), crop)
    }

    @Test
    fun inverseTouchMappingMatchesCroppedFramebufferCoordinates() {
        val fillCrop = VideoZoomTransform.computeSourceCrop(VideoZoomMode.FILL, 1600, 720, 2400, 1080)
        val norm = VideoZoomTransform.toNormalizedViewport(fillCrop, 1600, 720)
        assertEquals(0.10f, norm.uMin, 0.001f)
        assertEquals(0.90f, norm.uMax, 0.001f)
        assertEquals(0.10f, norm.vMin, 0.001f)
        assertEquals(0.90f, norm.vMax, 0.001f)

        // Center stays exact center
        val (cx, cy) = norm.mapTouch(0.5f, 0.5f)
        assertEquals(0.5f, cx, 0.0001f)
        assertEquals(0.5f, cy, 0.0001f)

        // Screen edges map to exact crop boundaries
        val (lx, ty) = norm.mapTouch(0f, 0f)
        assertEquals(0.10f, lx, 0.001f)
        assertEquals(0.10f, ty, 0.001f)

        val (rx, by) = norm.mapTouch(1f, 1f)
        assertEquals(0.90f, rx, 0.001f)
        assertEquals(0.90f, by, 0.001f)

        // Arbitrary bottom control tap maps inversely into the cropped region
        val (bx, by2) = norm.mapTouch(0.25f, 0.85f)
        assertEquals(0.30f, bx, 0.001f)
        assertEquals(0.78f, by2, 0.001f)
    }
}
