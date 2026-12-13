package com.thepp.tinymacro.shizuku

import com.thepp.tinymacro.data.TouchFixtures
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class TouchscreenMetadataTest {
    private val mapper = " (mode - direct):\n" + """
        Parameters:
          OrientationAware: true
          Orientation: ROTATION_0
        Calibration:
          touch.size.calibration: geometric
          touch.pressure.calibration: physical
          touch.orientation.calibration: interpolated
          touch.distance.calibration: none
        Affine Transformation:
          X scale: 1.000
          X ymix: 0.000
          X offset: 0.000
          Y xmix: 0.000
          Y scale: 1.000
          Y offset: 0.000
        SurfaceWidth: 1000px
        SurfaceHeight: 2000px
        SurfaceOrientation: 0
        Viewport: displayId=0, orientation=0, logicalFrame=[0, 0, 1000, 2000], physicalFrame=[0, 0, 1000, 2000], deviceSize=[1000, 2000]
    """.trimIndent()
    private val capabilities = """
        add device 1: /dev/input/event2
          name: "Fixture touchscreen"
          events:
            KEY (0001): 014a
            ABS (0003): 002f : value 0, min 0, max 9, fuzz 0, flat 0, resolution 0
                        0035 : value 100, min 0, max 999, fuzz 0, flat 0, resolution 0
                        0036 : value 200, min 0, max 1999, fuzz 0, flat 0, resolution 0
                        0039 : value -1, min 0, max 65535, fuzz 0, flat 0, resolution 0
          input props:
            INPUT_PROP_DIRECT
    """.trimIndent()

    @Test fun directTypeBCapabilitiesAndVerifiedDefaultCalibrationAreRecognized() {
        val caps = TouchscreenMetadata.parseCapabilities("/dev/input/event2", capabilities)
        assertEquals(4, caps.axes.size); assertEquals(0, caps.initialSlot); assertFalse(caps.touchDown)
        assertEquals("geometric", TouchscreenMetadata.calibration(mapper, TouchFixtures.config.display).sizeMode)
    }
    @Test fun startButtonStillDownIsDetectableBeforeCapture() {
        assertTrue(TouchscreenMetadata.parseCapabilities("/dev/input/event2", capabilities.replace("014a", "014a*")).touchDown)
    }
    @Test(expected = IOException::class) fun touchpadIsNotAcceptedAsTouchscreen() {
        TouchscreenMetadata.parseCapabilities("/dev/input/event2", capabilities.replace("INPUT_PROP_DIRECT", "INPUT_PROP_POINTER"))
    }
    @Test(expected = IOException::class) fun roundedExplicitCalibrationIsRejectedInsteadOfGuessed() {
        TouchscreenMetadata.calibration(mapper + "\n  touch.pressure.scale: 0.003", TouchFixtures.config.display)
    }
    @Test(expected = IOException::class) fun unknownVectorOrientationIsRejected() {
        TouchscreenMetadata.calibration(mapper.replace("interpolated", "vector"), TouchFixtures.config.display)
    }
    @Test(expected = IOException::class) fun croppedDisplayIsRejected() {
        TouchscreenMetadata.calibration(mapper.replace("physicalFrame=[0, 0, 1000, 2000]", "physicalFrame=[0, 100, 1000, 1900]"), TouchFixtures.config.display)
    }
    @Test(expected = IOException::class) fun playbackRequiresExactlyTheSameGeometry() {
        val current = TouchFixtures.config.copy(display = TouchFixtures.config.display.copy(width = 900))
        TouchFixtures.config.requireCompatible(current)
    }
}
