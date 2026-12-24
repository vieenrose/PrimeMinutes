package studio.primeminutes.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LargeTextTest {
    @Test fun theSystemAndAppScalesMultiply() {
        assertTrue("the app's size alone", stackCaptureButtons(1f, 1.3f))
        assertTrue(stackCaptureButtons(1.15f, 1.15f))
        assertFalse(stackCaptureButtons(1.3f, 0.95f))
    }
}
