package com.appause.android.ui.settings

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.appause.android.AppauseApp
import com.appause.android.data.pro.ProAccessStatus
import com.appause.android.data.pro.ProEntitlement
import com.appause.android.service.AccessibilityHealthState
import com.appause.android.service.AppauseAccessibilityService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * ViewModel for the Settings Screen.
 */
class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = (application as AppauseApp).repository
    private val settings = (application as AppauseApp).settingsDataStore
    val biliStoryBlock = settings.biliStoryBlock

    fun setBiliStoryBlock(enabled: Boolean) {
        viewModelScope.launch { settings.setBiliStoryBlock(enabled) }
    }

    val isEnabled: StateFlow<Boolean> = repository.isEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    val defaultPrompt: StateFlow<String> = repository.defaultPrompt
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")

    /** Whether Appause Pro is unlocked (gates the custom prompt editor). */
    val isPro: StateFlow<Boolean> = (application as AppauseApp).proState.isPro
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val entitlement: StateFlow<ProEntitlement> = (application as AppauseApp).proState.entitlement
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ProEntitlement(ProAccessStatus.FREE))

    private val systemStatus = (getApplication() as AppauseApp).systemStatus

    val language: StateFlow<String> = repository.language
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000),
            (application as AppauseApp).settingsDataStore.getLanguageSync())

    val themeMode: StateFlow<String> = repository.themeMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000),
            (application as AppauseApp).settingsDataStore.getThemeModeSync())

    // Permission/service status shared with Home and Onboarding (SystemStatusHolder).
    val accessibilityHealth: StateFlow<AccessibilityHealthState> get() = systemStatus.accessibilityHealth
    val isUsageAccessGranted: StateFlow<Boolean> get() = systemStatus.isUsageAccessGranted
    val isIgnoringBattery: StateFlow<Boolean> get() = systemStatus.isIgnoringBattery
    // "Display over other apps" (SYSTEM_ALERT_WINDOW): optional. The pause screen uses the
    // accessibility overlay first; this only helps the fallback window on some ROMs.
    val canDrawOverlays: StateFlow<Boolean> get() = systemStatus.canDrawOverlays

    /** Whether the persistent monitoring notification is shown. Default true. */
    val showNotification: StateFlow<Boolean> = (getApplication<Application>() as AppauseApp).settingsDataStore.showNotification
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    val showTemporaryPass: StateFlow<Boolean> = (getApplication<Application>() as AppauseApp).settingsDataStore.showTemporaryPass
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    init {
        // Initialise immediately so the permissions screen does not flash red
        // before the first ON_RESUME refresh.
        refreshServiceStatus()
    }

    /**
     * Re-read every permission/status that the Settings screen shows.
     *
     * Why we expose this as a manual refresh (instead of a lifecycle observer):
     * the user grants a permission in a *system* settings page and then navigates
     * BACK to Appause. On that return there is no reliable lifecycle event the
     * Composable can hook, so we re-query when the screen becomes visible. The
     * SettingsScreen calls this from a DisposableEffect on resume.
     */
    fun refreshServiceStatus() {
        systemStatus.refresh()
    }

    fun updateDefaultPrompt(prompt: String) {
        viewModelScope.launch {
            repository.setDefaultPrompt(prompt)
        }
    }

    /**
     * The 4 custom open-reason labels (Pro feature).
     * Each entry is the user's custom text, or "" to fall back to the default.
     */
    val reasons: StateFlow<List<String>> = repository.reasons
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), listOf("", "", "", ""))

    /** Persist one custom open-reason label (0=work,1=bored,2=messages,3=other). */
    fun updateReason(index: Int, value: String) {
        viewModelScope.launch {
            repository.setReason(index, value)
        }
    }

    fun setLanguage(languageCode: String, onComplete: () -> Unit = {}) {
        viewModelScope.launch {
            repository.setLanguage(languageCode)
            // Language is now saved to both DataStore and SharedPreferences.
            // Run the callback (typically an app restart) so the new locale
            // is guaranteed to be read by attachBaseContext on the new Activity.
            onComplete()
        }
    }

    /**
     * Persist the chosen theme mode ("system", "light", or "dark").
     * No restart needed — the Activities observe themeMode and recompose
     * with the new color scheme immediately.
     */
    fun setThemeMode(mode: String) {
        viewModelScope.launch {
            repository.setThemeMode(mode)
        }
    }

    /**
     * Toggle the persistent monitoring notification. Persists the choice and
     * asks the running service to add/remove the notification immediately so the
     * user sees the change without restarting Appause.
     */
    fun setShowNotification(show: Boolean) {
        viewModelScope.launch {
            (getApplication<Application>() as AppauseApp).settingsDataStore.setShowNotification(show)
            AppauseAccessibilityService.instance?.applyNotificationSetting()
        }
    }

    fun setShowTemporaryPass(show: Boolean) {
        viewModelScope.launch {
            (getApplication<Application>() as AppauseApp).settingsDataStore.setShowTemporaryPass(show)
        }
    }
}
