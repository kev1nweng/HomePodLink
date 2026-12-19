package io.github.kev1nweng.homepodlink

import android.Manifest
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumFlexibleTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private val TwoPaneWidth = 600.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen() {
    val context = LocalContext.current
    val store = remember { SettingsStore.get(context) }
    val settings by store.flow.collectAsStateWithLifecycle()
    val devices by LinkService.devices.collectAsStateWithLifecycle()
    val wifi by LinkService.wifi.collectAsStateWithLifecycle()
    var allowed by remember { mutableStateOf(LinkService.hasLocalNetwork(context)) }
    var asked by rememberSaveable { mutableStateOf(false) }
    var animate by remember { mutableStateOf(ValueAnimator.areAnimatorsEnabled()) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        asked = true
        allowed = LinkService.hasLocalNetwork(context)
        LinkService.startIfReady(context)
    }
    LifecycleResumeEffect(Unit) {
        allowed = LinkService.hasLocalNetwork(context)
        animate = ValueAnimator.areAnimatorsEnabled()
        LinkService.startIfReady(context)
        onPauseOrDispose {}
    }
    // 界面在前台时，音量键直接控制（第一台）HomePod。
    val activity = LocalActivity.current
    val keyTarget = devices.firstOrNull().takeIf { settings.volumeKeys }
    DisposableEffect(activity, keyTarget) {
        activity?.mediaController = keyTarget?.mediaController
        onDispose { activity?.mediaController = null }
    }

    fun change(new: Settings) {
        store.update(new)
        if (new.enabled) LinkService.startIfReady(context)
    }

    val ready = allowed && settings.enabled && wifi && devices.isNotEmpty()
    // 只有一台时，设备名就是页面标题，不再重复显示。
    val single = devices.singleOrNull().takeIf { ready }
    val singleUi = single?.ui?.collectAsStateWithLifecycle()?.value
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        Modifier.fillMaxSize().nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            val title = @Composable { Text(singleUi?.name ?: stringResource(R.string.app_name), maxLines = 1, overflow = TextOverflow.Ellipsis) }
            val status = singleUi?.let { ui -> @Composable { Text(stringResource(ui.status.label)) } }
            // 横屏高度有限，用紧凑标题栏把空间留给控制键。
            if (LocalConfiguration.current.screenHeightDp < 480) TopAppBar(title, status ?: {}, scrollBehavior = scroll)
            else MediumFlexibleTopAppBar(title, subtitle = status, scrollBehavior = scroll)
        },
    ) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= TwoPaneWidth
            val visible = maxHeight - padding.calculateTopPadding() - padding.calculateBottomPadding()
            val artworkSize = if (wide) (visible - 32.dp).coerceIn(160.dp, 360.dp) else minOf(maxWidth - 64.dp, visible - 490.dp).coerceIn(160.dp, 312.dp)
            val main: @Composable () -> Unit = {
                when {
                    !allowed -> Message(
                        R.string.permission_title, R.string.permission_body,
                        action = if (asked) R.string.permission_settings else R.string.permission_allow,
                        onAction = { if (asked) openAppSettings(context) else request.launch(requiredPermissions()) },
                    )
                    !settings.enabled -> Message(
                        R.string.disabled_title, R.string.disabled_body,
                        action = R.string.disabled_action, onAction = { change(settings.copy(enabled = true)) },
                    )
                    !wifi -> Message(R.string.offline_title, R.string.offline_body)
                    devices.isEmpty() -> Message(R.string.searching_title, R.string.searching_body, searching = true)
                    else -> devices.forEach { key(it.name) { NowPlayingPane(it, single == null, animate, wide, artworkSize) } }
                }
            }
            val scrolling = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding)
                .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp)
            Column(scrolling, Arrangement.spacedBy(40.dp), Alignment.CenterHorizontally) {
                main()
                SettingsSection(settings, ::change)
            }
        }
    }
}

private val LinkStatus.label: Int
    @StringRes get() = when (this) {
        LinkStatus.CONNECTING -> R.string.status_connecting
        LinkStatus.CONNECTED -> R.string.status_connected
        LinkStatus.STANDBY -> R.string.status_standby
        LinkStatus.FAILED -> R.string.status_failed
    }

private fun requiredPermissions() = buildList {
    if (Build.VERSION.SDK_INT >= 37) add(Manifest.permission.ACCESS_LOCAL_NETWORK)
    add(Manifest.permission.POST_NOTIFICATIONS)
}.toTypedArray()

private fun openAppSettings(context: Context) = context.startActivity(
    Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Message(
    @StringRes title: Int,
    @StringRes body: Int,
    searching: Boolean = false,
    @StringRes action: Int? = null,
    onAction: () -> Unit = {},
) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 40.dp),
        Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally,
    ) {
        if (searching) LoadingIndicator(Modifier.size(72.dp))
        else Icon(painterResource(R.drawable.ic_speaker), null, Modifier.size(64.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(title), Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineSmallEmphasized, textAlign = TextAlign.Center,
        )
        Text(
            stringResource(body), Modifier.widthIn(max = 360.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
        )
        if (action != null) Button(onAction, Modifier.padding(top = 8.dp)) { Text(stringResource(action)) }
    }
}

@Composable
private fun SettingsSection(settings: Settings, onChange: (Settings) -> Unit) {
    Column(Modifier.widthIn(max = 640.dp).fillMaxWidth(), Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
        Text(
            stringResource(R.string.settings),
            Modifier.padding(start = 16.dp, bottom = 10.dp).semantics { heading() },
            style = MaterialTheme.typography.titleSmallEmphasized, color = MaterialTheme.colorScheme.primary,
        )
        SettingRow(0, R.drawable.ic_speaker, R.string.setting_enabled, R.string.setting_enabled_body, settings.enabled) {
            onChange(settings.copy(enabled = it))
        }
        SettingRow(1, R.drawable.ic_volume, R.string.setting_keys, R.string.setting_keys_body, settings.volumeKeys) {
            onChange(settings.copy(volumeKeys = it))
        }
        SettingRow(2, R.drawable.ic_pause, R.string.setting_paused, R.string.setting_paused_body, settings.showPaused) {
            onChange(settings.copy(showPaused = it))
        }
    }
}

@Composable
private fun SettingRow(
    index: Int,
    @DrawableRes icon: Int,
    @StringRes title: Int,
    @StringRes body: Int,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) = SwitchRow(index, 3, title, body, checked, onChange) { Icon(painterResource(icon), null) }

/** 整行可点的开关，按 [index] / [count] 决定分段圆角。 */
@Composable
internal fun SwitchRow(
    index: Int,
    count: Int,
    @StringRes title: Int,
    @StringRes body: Int,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    leading: @Composable () -> Unit,
) {
    // 开关本身已经表达选中状态，因此选中时不再改变整行的颜色。
    val colors = ListItemDefaults.segmentedColors()
    SegmentedListItem(
        checked = checked,
        onCheckedChange = onChange,
        shapes = ListItemDefaults.segmentedShapes(index, count).let { it.copy(selectedShape = it.shape) },
        colors = colors.copy(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
            selectedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
            selectedContentColor = colors.contentColor,
            selectedLeadingContentColor = colors.leadingContentColor,
            selectedSupportingContentColor = colors.supportingContentColor,
        ),
        leadingContent = leading,
        trailingContent = { Switch(checked, null) },
        supportingContent = { Text(stringResource(body)) },
    ) { Text(stringResource(title)) }
}
