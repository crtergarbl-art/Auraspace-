package com.auraspace.app

import android.app.Application
import com.auraspace.app.agent.AgentOrchestrator
import com.auraspace.app.data.ScreenshotVaultManager
import com.auraspace.app.data.SpacePreferences
import com.auraspace.app.sandbox.ShizukuSandboxManager
import com.auraspace.app.sandbox.WebSandboxManager

class AuraApplication : Application() {

    lateinit var preferences: SpacePreferences
        private set
    lateinit var screenshotVault: ScreenshotVaultManager
        private set
    lateinit var webSandbox: WebSandboxManager
        private set
    lateinit var shizukuSandbox: ShizukuSandboxManager
        private set
    lateinit var orchestrator: AgentOrchestrator
        private set

    override fun onCreate() {
        super.onCreate()
        preferences = SpacePreferences(this)
        screenshotVault = ScreenshotVaultManager(this)
        webSandbox = WebSandboxManager(this)
        shizukuSandbox = ShizukuSandboxManager(this)
        orchestrator = AgentOrchestrator(
            context = this,
            preferences = preferences,
            screenshotVault = screenshotVault,
            primaryWebSandbox = webSandbox,
            shizukuSandbox = shizukuSandbox
        )
    }
}
