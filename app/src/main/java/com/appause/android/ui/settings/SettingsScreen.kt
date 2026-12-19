package com.appause.android.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Feedback
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.appause.android.BuildConfig
import com.appause.android.R
import com.appause.android.data.pro.ProAccessStatus
import com.appause.android.data.pro.ProEntitlement

/**
 * Settings hub — a category list that drills into sub-screens.
 *
 * Why a hub + sub-screens (a "secondary menu") instead of one long scroll?
 * The old single-page Settings crammed language, theme, four permission
 * toggles, Pro editors and debug info into one column, which was hard to scan.
 * Grouping into categories gives each topic its own screen with room to breathe.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onNavigateBack: () -> Unit,
    onNavigateToAppearance: () -> Unit,
    onNavigateToPermissions: () -> Unit,
    onNavigateToPause: () -> Unit,
    onNavigateToAbout: () -> Unit,
    onNavigateToPro: () -> Unit,
    onNavigateToFeedback: () -> Unit,
    onNavigateToDiagnostics: () -> Unit = {},
    viewModel: SettingsViewModel = viewModel()
) {
    val entitlement by viewModel.entitlement.collectAsStateWithLifecycle()

    // Order matters: the most-used items first.
    val categories = listOf(
        SettingsCategory(
            icon = Icons.Default.Palette,
            title = R.string.settings_category_appearance,
            subtitle = R.string.settings_category_appearance_desc,
            onClick = onNavigateToAppearance
        ),
        SettingsCategory(
            icon = Icons.Default.Shield,
            title = R.string.settings_category_permissions,
            subtitle = R.string.settings_category_permissions_desc,
            onClick = onNavigateToPermissions
        ),
        SettingsCategory(
            icon = Icons.Default.Timer,
            title = R.string.settings_category_pause,
            subtitle = R.string.settings_category_pause_desc,
            onClick = onNavigateToPause
        ),
        SettingsCategory(
            icon = Icons.Default.Feedback,
            title = R.string.settings_category_feedback,
            subtitle = null,
            onClick = onNavigateToFeedback
        ),
        SettingsCategory(
            icon = Icons.Default.Info,
            title = R.string.settings_category_about,
            subtitle = R.string.settings_category_about_desc,
            onClick = onNavigateToAbout
        )
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.title_settings)) },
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
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item { Spacer(modifier = Modifier.height(8.dp)) }
            item { ProBanner(entitlement = entitlement, onNavigateToPro = onNavigateToPro) }
            if (!BuildConfig.DEBUG && BuildConfig.BILI_STORY_ACTIVITIES.isNotBlank()) {
                item {
                    val enabled by viewModel.biliStoryBlock.collectAsStateWithLifecycle(initialValue = false)
                    BiliStoryExperimentCard(enabled, viewModel::setBiliStoryBlock)
                }
            }
            items(categories, key = { it.title }) { category ->
                CategoryItem(category = category)
            }
            addDiagnosticsEntry(onNavigateToDiagnostics)
            item { Spacer(modifier = Modifier.height(8.dp)) }
        }
    }
}


@Composable
internal fun BiliStoryExperimentCard(enabled: Boolean, onEnabledChange: (Boolean) -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.experiments_title),
                style = MaterialTheme.typography.titleMedium
            )
            Row(
                modifier = Modifier.fillMaxWidth().toggleable(
                    value = enabled,
                    role = Role.Switch,
                    onValueChange = onEnabledChange
                ),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(vertical = 8.dp)) {
                    Text(stringResource(R.string.bili_story_block_title))
                    Text(
                        text = stringResource(R.string.bili_story_block_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = enabled, onCheckedChange = null)
            }
        }
    }
}

private data class SettingsCategory(
    val icon: ImageVector,
    val title: Int,
    val subtitle: Int?,
    val badge: Int? = null,
    val onClick: () -> Unit
)

@Composable
private fun CategoryItem(category: SettingsCategory) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        onClick = category.onClick,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = category.icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(24.dp)
            )
            Spacer(modifier = Modifier.width(16.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(category.title),
                    style = MaterialTheme.typography.titleMedium
                )
                if (category.subtitle != null) {
                    Text(
                        text = stringResource(category.subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (category.badge != null) {
                Text(
                    text = stringResource(category.badge),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * Pro promo / status bar shown at the top of Settings — kept out of the category
 * list so Pro doesn't look like just another setting. It always opens the
 * same status and activation screen, including while Pro is active.
 */
@Composable
private fun ProBanner(
    entitlement: ProEntitlement,
    onNavigateToPro: () -> Unit
) {
    val isPro = entitlement.isPro
    val title = when (entitlement.status) {
        ProAccessStatus.TRIAL_ACTIVE, ProAccessStatus.EXPIRING_ACTIVE -> R.string.pro_settings_trial_active
        ProAccessStatus.LIFETIME -> R.string.pro_settings_lifetime
        ProAccessStatus.DEBUG -> R.string.pro_active_label
        ProAccessStatus.TRIAL_EXPIRED -> R.string.pro_settings_trial_expired
        ProAccessStatus.FREE -> R.string.pro_banner_title
    }
    val description = when (entitlement.status) {
        ProAccessStatus.TRIAL_ACTIVE, ProAccessStatus.EXPIRING_ACTIVE,
        ProAccessStatus.LIFETIME, ProAccessStatus.DEBUG -> R.string.pro_settings_open_status
        ProAccessStatus.TRIAL_EXPIRED -> R.string.pro_trial_already_used
        ProAccessStatus.FREE -> R.string.pro_settings_trial_available
    }
    if (isPro) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onNavigateToPro),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer
            )
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Star,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
                Icon(
                    imageVector = Icons.Default.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }
    } else {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onNavigateToPro),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primaryContainer
            )
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Star,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = stringResource(description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
                Icon(
                    imageVector = Icons.Default.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }
    }
}
