package app.plamotranslate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechEngineTest {
    @Test fun existingModelRequiresConsentBeforeVoiceLookupOrPlayback() {
        assertFalse(SpeechEngine.SUPERTONIC.canUseSupertonic(agreed = false, present = true))
        assertTrue(SpeechEngine.SUPERTONIC.canUseSupertonic(agreed = true, present = true))
    }

    @Test fun consentAloneDoesNotSelectSupertonic() {
        assertFalse(SpeechEngine.SUPERTONIC.canUseSupertonic(agreed = true, present = false))
        assertFalse(SpeechEngine.SYSTEM.canUseSupertonic(agreed = true, present = true))
    }
}
