package com.appause.android.ui.pro

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.appause.android.AppauseApp
import com.appause.android.data.pro.DebugActivationOverride
import com.appause.android.data.pro.DebugActivationStore
import com.appause.android.data.pro.ProState
import com.appause.android.data.pro.ProEntitlement
import com.appause.android.data.pro.RedeemResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class ProActivationUiState(
    val code: String = "",
    val isRedeeming: Boolean = false,
    val result: RedeemResult? = null,
    val showRedemptionDiagnostics: Boolean = false,
    /** True while the one-tap trial request is in flight, so the button can say so. */
    val isStartingTrial: Boolean = false,
    /**
     * True once a trial start on this screen has failed. It unlocks the code box
     * for a device with no trial on record (see canRedeemLifetimeCode). Kept in
     * memory only: after the app restarts, a new failed attempt shows it again.
     */
    val trialStartFailed: Boolean = false
)

/**
 * ViewModel for the Appause Pro screen.
 *
 * Handles the free/paid status plus trial start and activation-code redemption.
 * The verified license token is device-bound and stays in storage; it is never
 * surfaced to the user, so there is no import/export action here.
 */
class ProViewModel(application: Application) : AndroidViewModel(application) {

    private val proState = (application as AppauseApp).proState

    val isPro: StateFlow<Boolean> = proState.isPro
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val entitlement: StateFlow<ProEntitlement> = proState.entitlement
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ProEntitlement(com.appause.android.data.pro.ProAccessStatus.FREE))

    /** A one-shot message key for the UI to show (e.g. "pro_redeem_invalid"). */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _activation = MutableStateFlow(ProActivationUiState())
    internal val activation = _activation.asStateFlow()

    /** Debug-only unlock — the UI only calls this in debug builds. */
    fun unlockProDebug() {
        viewModelScope.launch {
            proState.unlockProDebug()
            _message.value = "pro_debug_unlocked"
        }
    }

    /**
     * The debug-build activation override currently in force.
     *
     * Always [DebugActivationOverride.None] on a release build, because the
     * release store has no debug implementation and never reads any storage.
     */
    internal val debugActivationOverride: StateFlow<DebugActivationOverride> =
        DebugActivationStore.overrideFlow(getApplication())
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5000),
                DebugActivationOverride.None
            )

    /** Debug-only: simulate a successful activation for the next seven days. */
    fun activateDebugForSevenDays() {
        viewModelScope.launch {
            DebugActivationStore.activateForDays(getApplication())
        }
    }

    /** Debug-only: force the not-activated state, even with a real license. */
    fun cancelDebugActivation() {
        viewModelScope.launch {
            DebugActivationStore.cancel(getApplication())
        }
    }

    /** Debug-only: drop the override and read the real activation state again. */
    fun clearDebugActivation() {
        viewModelScope.launch {
            DebugActivationStore.clear(getApplication())
        }
    }

    fun updateCode(code: String) {
        _activation.update { if (it.isRedeeming) it else it.copy(code = code) }
    }

    /** Keep the code in memory across rotation so a failed attempt can be retried. */
    fun redeemCode() {
        val current = _activation.value
        if (current.isRedeeming || current.result != null || current.code.isBlank()) return
        _activation.value = current.copy(isRedeeming = true)
        viewModelScope.launch {
            val result = try {
                proState.redeemCode(current.code, trialStartFailed = current.trialStartFailed)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                RedeemResult.Error("unexpected_error")
            }
            _activation.update {
                it.copy(
                    code = if (result == RedeemResult.Success) "" else it.code,
                    isRedeeming = false,
                    result = result,
                    showRedemptionDiagnostics = result is RedeemResult.Error
                )
            }
        }
    }

    /** Start the one-time seven-day trial from the Pro screen. */
    fun startTrial() {
        // Ignore repeated taps while the first request is still waiting for the server.
        if (_activation.value.isStartingTrial) return
        _activation.update { it.copy(isStartingTrial = true) }
        viewModelScope.launch {
            val result = try {
                proState.startTrial()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                RedeemResult.Error("unexpected_error")
            }
            _activation.update {
                it.copy(
                    isStartingTrial = false,
                    result = result,
                    showRedemptionDiagnostics = false,
                    trialStartFailed = it.trialStartFailed || result is RedeemResult.Error
                )
            }
        }
    }

    fun clearMessage() {
        _message.value = null
    }

    fun clearRedeemResult() {
        _activation.update { it.copy(result = null, showRedemptionDiagnostics = false) }
    }
}
