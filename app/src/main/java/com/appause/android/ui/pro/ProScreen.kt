package com.appause.android.ui.pro

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.appause.android.BuildConfig
import com.appause.android.R
import com.appause.android.data.pro.ProAccessStatus
import com.appause.android.data.pro.ProEntitlement
import com.appause.android.data.pro.RedeemResult
import com.appause.android.data.pro.canRedeemLifetimeCode
import com.appause.android.data.pro.remainingTrialMillis
import com.appause.android.util.supportEmailIntent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * Appause Pro screen — shows the free/Pro comparison and lets the user start
 * the trial or redeem an activation code against the server.
 *
 * The verified license token is device-bound and never surfaced in the UI: it
 * only verifies on the device it was issued to, so there is no user-facing
 * import/export or "restore on another phone" path.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProScreen(
    onNavigateBack: () -> Unit,
    viewModel: ProViewModel = viewModel()
) {
    val entitlement by viewModel.entitlement.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val activation by viewModel.activation.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val trialExpiresAt = entitlement.expiresAt
    val actions = proPageActions(entitlement.status)
    var countdownNowMillis by remember(trialExpiresAt) {
        mutableStateOf(System.currentTimeMillis())
    }

    LaunchedEffect(entitlement.status, trialExpiresAt) {
        if (entitlement.status != ProAccessStatus.TRIAL_ACTIVE || trialExpiresAt == null) {
            return@LaunchedEffect
        }
        val wallClockAnchor = System.currentTimeMillis()
        val elapsedRealtimeAnchor = SystemClock.elapsedRealtime()
        while (true) {
            val monotonicWallTime = wallClockAnchor +
                (SystemClock.elapsedRealtime() - elapsedRealtimeAnchor)
            countdownNowMillis = maxOf(System.currentTimeMillis(), monotonicWallTime)
            val remaining = remainingTrialMillis(trialExpiresAt, countdownNowMillis)
            if (remaining == 0L) break
            delay(minOf(remaining, if (remaining <= 60_000L) 1_000L else 60_000L))
        }
    }

    // Show transient messages as a toast, then clear them.
    LaunchedEffect(message) {
        val currentMessage = message ?: return@LaunchedEffect
        val resId = when (currentMessage) {
            "pro_redeem_limit" -> R.string.pro_redeem_limit
            "pro_redeem_invalid" -> R.string.pro_redeem_invalid
            "pro_redeem_not_configured" -> R.string.pro_redeem_not_configured
            "pro_redeem_verify_failed" -> R.string.pro_redeem_verify_failed
            "pro_redeem_failed" -> R.string.pro_redeem_failed
            else -> proDebugMessageResId(currentMessage)
        }
        resId?.let { Toast.makeText(context, context.getString(it), Toast.LENGTH_SHORT).show() }
        viewModel.clearMessage()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.pro_title)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // ── Current status ──
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = entitlementStatusText(entitlement),
                        style = MaterialTheme.typography.titleMedium,
                        color = if (entitlement.isPro) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (actions.showTrialCountdown && trialExpiresAt != null) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            stringResource(R.string.pro_trial_ends, formatEntitlementDate(trialExpiresAt)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val countdown = trialCountdownParts(trialExpiresAt, countdownNowMillis)
                        Text(
                            text = when (countdown.unit) {
                                TrialCountdownUnit.DAYS_HOURS -> stringResource(
                                    R.string.pro_trial_remaining_days_hours,
                                    countdown.first,
                                    countdown.second
                                )
                                TrialCountdownUnit.HOURS_MINUTES -> stringResource(
                                    R.string.pro_trial_remaining_hours_minutes,
                                    countdown.first,
                                    countdown.second
                                )
                                TrialCountdownUnit.MINUTES -> stringResource(
                                    R.string.pro_trial_remaining_minutes,
                                    countdown.first
                                )
                                TrialCountdownUnit.SECONDS -> stringResource(
                                    R.string.pro_trial_remaining_seconds,
                                    countdown.first
                                )
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    if (actions.showTrialStart) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(stringResource(R.string.pro_trial_start_desc), style = MaterialTheme.typography.bodySmall)
                        Spacer(modifier = Modifier.height(8.dp))
                        Button(
                            onClick = viewModel::startTrial,
                            enabled = !activation.isStartingTrial,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            val label = if (activation.isStartingTrial) {
                                R.string.pro_trial_starting
                            } else {
                                R.string.pro_trial_start
                            }
                            Text(stringResource(label))
                        }
                    }
                }
            }

            // ── Permanent free core and the current stage ──
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(stringResource(R.string.pro_free_forever), style = MaterialTheme.typography.bodyMedium)
                    Spacer(modifier = Modifier.height(8.dp))
                    val stageDescription = when (entitlement.status) {
                        ProAccessStatus.FREE -> R.string.pro_early_access_desc
                        ProAccessStatus.TRIAL_ACTIVE -> R.string.pro_trial_active_desc
                        ProAccessStatus.TRIAL_EXPIRED -> R.string.pro_trial_expired_desc
                        ProAccessStatus.LIFETIME -> R.string.pro_lifetime_active_desc
                        ProAccessStatus.EXPIRING_ACTIVE -> R.string.pro_status_pro
                        ProAccessStatus.DEBUG -> R.string.pro_status_debug
                    }
                    Text(stringResource(stageDescription), style = MaterialTheme.typography.bodySmall)
                    if (actions.showLifetimeCode) {
                        val subject = stringResource(R.string.pro_request_code_email_subject)
                        val body = stringResource(R.string.pro_request_code_email_body)
                        Spacer(modifier = Modifier.height(8.dp))
                        Button(
                            onClick = {
                                try {
                                    context.startActivity(supportEmailIntent(subject, body))
                                } catch (_: ActivityNotFoundException) {
                                    Toast.makeText(
                                        context,
                                        R.string.pro_request_code_no_email_app,
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.pro_request_code))
                        }
                    }
                }
            }

            // A redeemed lifetime entitlement is a status page, without upgrade prompts.
            if (!actions.lifetimeStatusOnly) Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    // Column headers — Pro header is emphasized.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Spacer(modifier = Modifier.weight(1.4f))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.pro_compare_header_free),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Surface(
                            color = MaterialTheme.colorScheme.primary,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = stringResource(R.string.pro_compare_header_pro),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onPrimary,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(vertical = 5.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    CompareRow(
                        label = stringResource(R.string.pro_feature_groups),
                        free = stringResource(R.string.pro_free_groups),
                        pro = stringResource(R.string.pro_pro_groups)
                    )
                    CompareRow(
                        label = stringResource(R.string.pro_feature_reremind),
                        free = null,
                        pro = stringResource(R.string.pro_pro_reremind)
                    )
                    CompareRow(
                        label = stringResource(R.string.pro_feature_prompt),
                        free = null,
                        pro = stringResource(R.string.pro_pro_prompt)
                    )
                    CompareRow(
                        label = stringResource(R.string.pro_feature_reasons),
                        free = null,
                        pro = stringResource(R.string.pro_pro_reasons)
                    )

                    // ── "More coming soon" footer ──
                    Spacer(modifier = Modifier.height(14.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.pro_coming_soon_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.pro_coming_soon),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // ── Activate (only when not Pro yet) ──
            // Normally shown after the trial ends; also shown when a trial start just
            // failed, so a user who already has a code is not left with no way in.
            if (canRedeemLifetimeCode(entitlement.status, activation.trialStartFailed)) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.pro_activate_title), style = MaterialTheme.typography.titleMedium)
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            stringResource(R.string.pro_activate_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedTextField(
                            value = activation.code,
                            onValueChange = viewModel::updateCode,
                            enabled = !activation.isRedeeming,
                            label = { Text(stringResource(R.string.pro_enter_code)) },
                            placeholder = { Text(stringResource(R.string.pro_code_hint)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Button(
                            onClick = viewModel::redeemCode,
                            enabled = !activation.isRedeeming && activation.code.isNotBlank(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            val label = if (activation.isRedeeming) {
                                R.string.pro_redeeming
                            } else {
                                R.string.pro_redeem_online
                            }
                            Text(stringResource(label))
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            stringResource(R.string.pro_redeem_needs_network),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                    }
                }
            }

            ProDebugTools(viewModel = viewModel)
        }
    }

    // Dialog: explicit success / failure feedback for Pro activation.
    val r = activation.result
    if (r != null) {
        when (r) {
            is RedeemResult.Success -> {
                AlertDialog(
                    onDismissRequest = viewModel::clearRedeemResult,
                    title = { Text(stringResource(R.string.pro_activated_success)) },
                    text = { Text(stringResource(R.string.pro_activated_success_desc)) },
                    confirmButton = {
                        TextButton(onClick = viewModel::clearRedeemResult) {
                            Text(stringResource(R.string.pro_dialog_ok))
                        }
                    }
                )
            }
            is RedeemResult.TrialStarted -> {
                AlertDialog(
                    onDismissRequest = viewModel::clearRedeemResult,
                    title = { Text(stringResource(R.string.pro_trial_started_title)) },
                    text = { Text(stringResource(R.string.pro_trial_started_desc)) },
                    confirmButton = {
                        TextButton(onClick = viewModel::clearRedeemResult) {
                            Text(stringResource(R.string.pro_dialog_ok))
                        }
                    }
                )
            }
            is RedeemResult.Error -> {
                val httpStatus = if (activation.showRedemptionDiagnostics) redemptionHttpStatus(r.reason) else null
                val (msgRes, hintRes) = when (r.reason) {
                    "invalid_code" -> R.string.pro_redeem_invalid to null
                    "device_limit_reached" -> R.string.pro_redeem_limit to null
                    "worker_not_configured" -> R.string.pro_redeem_not_configured to null
                    "token_verify_failed" -> R.string.pro_redeem_verify_failed to null
                    "network_error" -> R.string.pro_redeem_network to R.string.pro_redeem_network_hint
                    "network_timeout" -> R.string.pro_redeem_network_timeout to null
                    "network_dns_failed" -> R.string.pro_redeem_network_dns_failed to null
                    "network_tls_failed" -> R.string.pro_redeem_network_tls_failed to null
                    "network_connection_failed" -> R.string.pro_redeem_network_connection_failed to null
                    "device_key_unavailable" -> R.string.pro_redeem_device_key_unavailable to null
                    "response_invalid" -> R.string.pro_redeem_response_invalid to null
                    "response_token_missing" -> R.string.pro_redeem_response_token_missing to null
                    "license_key_unavailable" -> R.string.pro_redeem_license_key_unavailable to null
                    "license_format_invalid" -> R.string.pro_redeem_license_format_invalid to null
                    "license_signature_invalid" -> R.string.pro_redeem_license_signature_invalid to null
                    "license_expired" -> R.string.pro_redeem_license_expired to null
                    "license_binding_missing" -> R.string.pro_redeem_license_binding_missing to null
                    "license_device_mismatch" -> R.string.pro_redeem_license_device_mismatch to null
                    "license_save_failed" -> R.string.pro_redeem_license_save_failed to null
                    "signing_failed" -> R.string.pro_redeem_signing_failed to null
                    "bad_request" -> R.string.pro_redeem_bad_request to null
                    "unexpected_error" -> R.string.pro_redeem_unexpected_error to null
                    "already_active" -> R.string.pro_already_active to null
                    "trial_expired" -> if (activation.showRedemptionDiagnostics) {
                        R.string.pro_redeem_code_expired to null
                    } else {
                        R.string.pro_trial_already_used to null
                    }
                    "trial_not_expired" -> R.string.pro_redeem_after_trial to null
                    else -> R.string.pro_redeem_failed to null
                }
                AlertDialog(
                    onDismissRequest = viewModel::clearRedeemResult,
                    title = { Text(stringResource(R.string.pro_redeem_failed_title)) },
                    dismissButton = {
                        if (activation.showRedemptionDiagnostics) {
                            val label = stringResource(R.string.pro_copy_redemption_diagnostics)
                            TextButton(onClick = {
                                val clipboard = context.getSystemService(ClipboardManager::class.java)
                                    ?: return@TextButton
                                clipboard.setPrimaryClip(
                                    ClipData.newPlainText(label, redemptionDiagnostics(r.reason))
                                )
                                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                                    Toast.makeText(
                                        context,
                                        R.string.pro_redemption_diagnostics_copied,
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }) {
                                Text(label)
                            }
                        }
                    },
                    text = {
                        Column {
                            Text(
                                if (httpStatus != null) stringResource(R.string.pro_redeem_http_error, httpStatus)
                                else stringResource(msgRes)
                            )
                            if (hintRes != null) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    stringResource(hintRes),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            // A failed trial start (diagnostics are only for code redemption)
                            // has just revealed the code box below; point the user to it.
                            if (activation.trialStartFailed && !activation.showRedemptionDiagnostics) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    stringResource(R.string.pro_trial_failed_code_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = viewModel::clearRedeemResult) {
                            Text(stringResource(R.string.pro_dialog_ok))
                        }
                    }
                )
            }
        }
    }
}

private fun redemptionHttpStatus(reason: String): String? =
    Regex("http_([1-5][0-9]{2})").matchEntire(reason)?.groupValues?.get(1)

internal fun redemptionDiagnostics(reason: String): String {
    // Only copy recognized error codes. A server response can supply arbitrary text.
    val (stage, code) = when (reason) {
        "already_active", "trial_not_expired" -> "eligibility" to reason
        "worker_not_configured" -> "configuration" to reason
        "device_key_unavailable" -> "device_key" to reason
        "network_timeout", "network_dns_failed", "network_tls_failed", "network_connection_failed" ->
            "network" to reason
        "response_invalid", "response_token_missing" -> "response" to reason
        "token_verify_failed", "license_format_invalid", "license_signature_invalid", "license_expired",
        "license_binding_missing", "license_device_mismatch", "license_key_unavailable" ->
            "license_verification" to reason
        "license_save_failed" -> "license_storage" to reason
        "invalid_code", "device_limit_reached", "bad_request", "trial_expired", "signing_failed" ->
            "server" to reason
        "unexpected_error" -> "app" to reason
        else -> if (redemptionHttpStatus(reason) != null) {
            "server" to reason
        } else {
            "server" to "unknown_error"
        }
    }
    return "Appause ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})\n" +
        "Operation: lifetime_redemption\nStage: $stage\nError: $code"
}

/**
 * One row in the Free/Pro comparison table.
 * The Pro cell is rendered inside a filled pill so the Pro column stands out.
 * @param free text for the free tier, or null to show a cross (not included).
 * @param pro text for the Pro tier.
 */
@Composable
private fun CompareRow(label: String, free: String?, pro: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1.4f)
        )
        Spacer(modifier = Modifier.width(8.dp))
        // Free cell — centered; cross if not included.
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
            if (free == null) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    modifier = Modifier.width(18.dp)
                )
            } else {
                Text(
                    text = free,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        // Pro cell — highlighted pill.
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.weight(1f)
        ) {
            Row(
                modifier = Modifier.padding(vertical = 7.dp, horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.width(16.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = pro,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Composable
private fun entitlementStatusText(entitlement: ProEntitlement): String = when (entitlement.status) {
    ProAccessStatus.FREE -> stringResource(R.string.pro_status_free)
    ProAccessStatus.TRIAL_ACTIVE -> stringResource(R.string.pro_status_trial_active)
    ProAccessStatus.TRIAL_EXPIRED -> stringResource(R.string.pro_status_trial_expired)
    ProAccessStatus.EXPIRING_ACTIVE -> stringResource(R.string.pro_status_pro)
    ProAccessStatus.LIFETIME -> stringResource(R.string.pro_status_lifetime)
    ProAccessStatus.DEBUG -> stringResource(R.string.pro_status_debug)
}

private fun formatEntitlementDate(expiresAt: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(expiresAt))

internal data class ProPageActions(
    val showTrialStart: Boolean,
    val showTrialCountdown: Boolean,
    val showLifetimeCode: Boolean,
    val lifetimeStatusOnly: Boolean
)

internal fun proPageActions(status: ProAccessStatus): ProPageActions = when (status) {
    ProAccessStatus.FREE -> ProPageActions(true, false, false, false)
    ProAccessStatus.TRIAL_ACTIVE -> ProPageActions(false, true, false, false)
    ProAccessStatus.TRIAL_EXPIRED -> ProPageActions(false, false, true, false)
    ProAccessStatus.LIFETIME -> ProPageActions(false, false, false, true)
    ProAccessStatus.EXPIRING_ACTIVE, ProAccessStatus.DEBUG -> ProPageActions(false, false, false, false)
}

internal enum class TrialCountdownUnit { DAYS_HOURS, HOURS_MINUTES, MINUTES, SECONDS }

internal data class TrialCountdownParts(
    val unit: TrialCountdownUnit,
    val first: Int,
    val second: Int = 0
)

internal fun trialCountdownParts(expiresAtMillis: Long, nowMillis: Long): TrialCountdownParts {
    val remaining = remainingTrialMillis(expiresAtMillis, nowMillis)
    val totalSeconds = (remaining + 999L) / 1_000L
    return when {
        totalSeconds >= 24 * 60 * 60 -> TrialCountdownParts(
            TrialCountdownUnit.DAYS_HOURS,
            (totalSeconds / (24 * 60 * 60)).toInt(),
            ((totalSeconds / 3_600) % 24).toInt()
        )
        totalSeconds >= 60 * 60 -> TrialCountdownParts(
            TrialCountdownUnit.HOURS_MINUTES,
            (totalSeconds / 3_600).toInt(),
            ((totalSeconds / 60) % 60).toInt()
        )
        totalSeconds >= 60 -> TrialCountdownParts(
            TrialCountdownUnit.MINUTES,
            ((totalSeconds + 59) / 60).toInt()
        )
        else -> TrialCountdownParts(TrialCountdownUnit.SECONDS, totalSeconds.toInt())
    }
}
