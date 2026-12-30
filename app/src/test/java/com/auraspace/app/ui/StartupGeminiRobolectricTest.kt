package com.auraspace.app.ui

import androidx.test.core.app.ApplicationProvider
import com.auraspace.app.AuraApplication
import com.auraspace.app.ai.configureAppCheck
import com.auraspace.app.model.AiProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StartupGeminiRobolectricTest {

    @Test
    fun `startup selects builtin gemini by default and preserves all other providers`() {
        val app = ApplicationProvider.getApplicationContext<AuraApplication>()
        configureAppCheck(app, null)

        val vm = AuraSpaceViewModel(app)
        val selected = vm.selectedProfile()
        assertNotNull(selected)
        assertEquals(AiProvider.GEMINI_BUILTIN, selected?.provider)
        assertEquals("preset_gemini_builtin", selected?.id)
        assertTrue(vm.profiles.value.any { it.provider == AiProvider.GROQ_DEEPSEEK })
        assertTrue(vm.profiles.value.any { it.provider == AiProvider.OPENROUTER_FREE })
        assertTrue(vm.profiles.value.any { it.provider == AiProvider.OPENAI })
    }

    @Test
    fun `startup resets non-gemini saved selection back to gemini while preserving ready gemini selection`() {
        val app = ApplicationProvider.getApplicationContext<AuraApplication>()
        val profiles = app.preferences.loadProfiles()

        // If user previously left Groq or unkeyed Studio Gemini selected, next launch still starts on Gemini.
        assertEquals(
            "preset_gemini_builtin",
            AuraSpaceViewModel.resolveStartupGeminiProfileId(profiles, "preset_groq_free")
        )
        assertEquals(
            "preset_gemini_builtin",
            AuraSpaceViewModel.resolveStartupGeminiProfileId(profiles, "preset_gemini_studio_key")
        )
        // If user selected another built-in Gemini tier (3.8 Flash), keep that ready Gemini tier.
        assertEquals(
            "preset_gemini_38_builtin",
            AuraSpaceViewModel.resolveStartupGeminiProfileId(profiles, "preset_gemini_38_builtin")
        )
    }
}
