package com.echelon.isolation.device

import com.echelon.isolation.model.MicDirectionPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Pixel11ProOptimizerTest {

    @Test
    fun `pixel 11 pro and tensor g6 detection handles target and non-pixel devices`() {
        assertTrue(Pixel11ProOptimizer.isPixelDevice("Google", "Pixel 11 Pro"))
        assertTrue(Pixel11ProOptimizer.isPixel11ProOrTensorG6("Google", "Pixel 11 Pro", "Tensor G6"))
        assertTrue(Pixel11ProOptimizer.isPixel11ProOrTensorG6("Google", "Pixel 11 Pro XL", "GS601"))
        assertFalse(Pixel11ProOptimizer.isPixel11ProOrTensorG6("Samsung", "Galaxy S26", "Snapdragon"))
    }

    @Test
    fun `thermal headroom governor adapts background batch interval cleanly`() {
        assertEquals(6, Pixel11ProOptimizer.computeEffectiveBatchIntervalSec(6, thermalStatus = 0, thermalHeadroom = 0.45f))
        assertEquals(8, Pixel11ProOptimizer.computeEffectiveBatchIntervalSec(6, thermalStatus = 2, thermalHeadroom = 0.70f))
        assertEquals(8, Pixel11ProOptimizer.computeEffectiveBatchIntervalSec(6, thermalStatus = 1, thermalHeadroom = 0.88f))
        assertEquals(10, Pixel11ProOptimizer.computeEffectiveBatchIntervalSec(6, thermalStatus = 3, thermalHeadroom = 0.96f))
    }

    @Test
    fun `directional microphone field dimension tightens on foreground voice lock`() {
        assertEquals(
            0.0f,
            Pixel11ProOptimizer.computePreferredFieldDimension(true, MicDirectionPreset.OMNI),
            0.001f
        )
        assertEquals(
            0.65f,
            Pixel11ProOptimizer.computePreferredFieldDimension(true, MicDirectionPreset.AWAY_FACING_CROWD),
            0.001f
        )
        assertEquals(
            0.25f,
            Pixel11ProOptimizer.computePreferredFieldDimension(false, MicDirectionPreset.AWAY_FACING_CROWD),
            0.001f
        )
    }
}
