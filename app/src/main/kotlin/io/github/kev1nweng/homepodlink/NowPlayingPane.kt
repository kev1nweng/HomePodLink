package io.github.kev1nweng.homepodlink

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconToggleButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.kev1nweng.homepodlink.core.Command
import io.github.kev1nweng.homepodlink.core.NowPlaying
import io.github.kev1nweng.homepodlink.core.PlayState
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** [wide] 时封面与控制并排；[artworkSize] 由窗口高度决定，保证控制键始终在首屏。 */
@Composable
fun NowPlayingPane(controller: DeviceController, showName: Boolean, animate: Boolean, wide: Boolean, artworkSize: Dp) {
    val ui by controller.ui.collectAsStateWithLifecycle()
    val playing = ui.playing.state == PlayState.PLAYING
    if (wide) {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(32.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
            Artwork(ui.artwork, playing, ui.loading, artworkSize)
            Controls(controller, ui, playing, showName, animate, Modifier.weight(1f, fill = false), compact = true)
        }
    } else {
        Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(18.dp), Alignment.CenterHorizontally) {
            Artwork(ui.artwork, playing, ui.loading, artworkSize)
            Controls(controller, ui, playing, showName, animate)
        }
    }
}

@Composable
private fun Controls(
    controller: DeviceController, ui: DeviceUi, playing: Boolean, showName: Boolean, animate: Boolean,
    modifier: Modifier = Modifier, compact: Boolean = false,
) {
    val p = ui.playing
    Column(modifier.widthIn(max = 480.dp).fillMaxWidth(), Arrangement.spacedBy(if (compact) 8.dp else 18.dp)) {
        if (showName) Text(ui.name, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMediumEmphasized)
        Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(4.dp)) {
            Text(
                p.title ?: stringResource(R.string.nothing_playing),
                style = MaterialTheme.typography.headlineMediumEmphasized, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            val detail = listOfNotNull(p.artist, p.album).filter { it.isNotBlank() }.joinToString(" · ")
            Text(
                if (p.title == null) stringResource(if (ui.cast == CastState.ON) R.string.cast_idle_hint else R.string.nothing_playing_hint) else detail,
                style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (p.title == null) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis,
            )
        }
        if (p.title != null && p.durationMs != null) Progress(p, playing, animate) { controller.command(Command.SEEK, it) }
        Transport(p, playing, controller, if (compact) 64.dp else 88.dp)
        ui.volume?.let { Volume(it, controller::setVolume) }
        Cast(ui.cast, controller.avOffset, controller::setCasting, controller::setAvOffset)
        ui.message?.let {
            Text(
                it, Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

/** 暂停时封面略微缩小，与波形变平一起提示播放状态。 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Artwork(art: Bitmap?, playing: Boolean, loading: Boolean, size: Dp) {
    val scale by animateFloatAsState(
        if (playing || art == null) 1f else 0.94f, MaterialTheme.motionScheme.slowSpatialSpec(), label = "artwork",
    )
    val modifier = Modifier.size(size)
        .graphicsLayer { scaleX = scale; scaleY = scale }.clip(MaterialTheme.shapes.extraLarge)
    // 切歌通常很快，稍等片刻才显示加载动画，避免一闪而过。
    var slow by remember { mutableStateOf(false) }
    LaunchedEffect(loading) { slow = false; if (loading) { delay(250); slow = true } }
    Box(contentAlignment = Alignment.Center) {
        if (art != null) {
            Image(remember(art) { art.asImageBitmap() }, stringResource(R.string.artwork), modifier, contentScale = ContentScale.Crop)
        } else {
            Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh), Alignment.Center) {
                Icon(painterResource(R.drawable.ic_speaker), null, Modifier.size(96.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        val label = stringResource(R.string.loading)
        AnimatedVisibility(
            slow, enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()) + scaleIn(MaterialTheme.motionScheme.fastSpatialSpec()),
            exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()) + scaleOut(MaterialTheme.motionScheme.fastSpatialSpec()),
        ) { ContainedLoadingIndicator(Modifier.size(72.dp).semantics { contentDescription = label }) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Progress(p: NowPlaying, playing: Boolean, animate: Boolean, onSeek: (Long) -> Unit) {
    val duration = p.durationMs ?: return
    var drag by remember(p.itemId) { mutableStateOf<Float?>(null) }

    fun current() = (p.positionNow().toFloat() / duration).coerceIn(0f, 1f)
    val slider = remember(p.itemId) { SliderState(current()) }
    val dragging = drag != null
    // 两次报告之间按播放速率逐帧推算位置。只更新滑块状态，不会每帧重组界面。
    LaunchedEffect(p, playing, dragging) {
        if (dragging) return@LaunchedEffect
        do withFrameMillis { slider.value = current() } while (playing)
    }
    val seconds by remember(slider, duration) { derivedStateOf { (slider.value * duration / 1000).toLong() } }
    val elapsed = time(seconds * 1000)
    val total = time(duration)
    val label = stringResource(R.string.progress)
    val value = stringResource(R.string.progress_value, elapsed, total)
    val enabled = p.supports(Command.SEEK)
    val interaction = remember { MutableInteractionSource() }
    Column {
        Slider(
            state = slider,
            onValueChange = { drag = it; slider.value = it },
            onValueChangeFinished = { drag?.let { onSeek((it * duration).toLong()) }; drag = null },
            enabled = enabled,
            interactionSource = interaction,
            modifier = Modifier.semantics { contentDescription = label; stateDescription = value },
            thumb = { SliderDefaults.Thumb(interaction, enabled = enabled) },
            track = { state ->
                LinearWavyProgressIndicator(
                    progress = { state.value },
                    modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
                    amplitude = { if (playing && animate) 1f else 0f },
                )
            },
        )
        Row(Modifier.clearAndSetSemantics {}) {
            val style = MaterialTheme.typography.labelLarge
            val color = MaterialTheme.colorScheme.onSurfaceVariant
            Text(elapsed, Modifier.weight(1f), style = style, color = color)
            Text(total, style = style, color = color)
        }
    }
}

@Composable
private fun Transport(p: NowPlaying, playing: Boolean, controller: DeviceController, height: Dp) {
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        val side = Modifier.weight(1f).height(height)
        val sideShapes = IconButtonDefaults.shapes(IconButtonDefaults.largeRoundShape, IconButtonDefaults.largePressedShape)
        FilledTonalIconButton({ controller.command(Command.PREVIOUS) }, sideShapes, side, p.supports(Command.PREVIOUS)) {
            Icon(painterResource(R.drawable.ic_previous), stringResource(R.string.previous), Modifier.size(32.dp))
        }
        val label = stringResource(if (playing) R.string.pause else R.string.play)
        FilledIconToggleButton(
            checked = playing,
            onCheckedChange = { controller.toggle() },
            shapes = IconButtonDefaults.toggleableShapes(
                IconButtonDefaults.largeRoundShape, IconButtonDefaults.largePressedShape, IconButtonDefaults.largeSquareShape,
            ),
            modifier = Modifier.weight(1.6f).height(height),
            enabled = p.title != null,
            // 图标已说明动作，暂停时也保持主色，让主操作始终最醒目。
            colors = IconButtonDefaults.filledIconToggleButtonColors(
                containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary,
                checkedContainerColor = MaterialTheme.colorScheme.primary, checkedContentColor = MaterialTheme.colorScheme.onPrimary,
            ),
        ) {
            Icon(painterResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play), label, Modifier.size(44.dp))
        }
        FilledTonalIconButton({ controller.command(Command.NEXT) }, sideShapes, side, p.supports(Command.NEXT)) {
            Icon(painterResource(R.drawable.ic_next), stringResource(R.string.next), Modifier.size(32.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Volume(volume: Int, onChange: (Int) -> Unit) {
    val label = stringResource(R.string.volume)
    val value = stringResource(R.string.volume_value, volume)
    val interaction = remember { MutableInteractionSource() }
    val slider = remember { SliderState(volume.toFloat(), 0, 0f..100f) }.apply { this.value = volume.toFloat() }
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_volume), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Slider(
            state = slider,
            onValueChange = { onChange(it.toInt()) },
            interactionSource = interaction,
            modifier = Modifier.weight(1f).semantics { contentDescription = label; stateDescription = value },
            thumb = { SliderDefaults.Thumb(interaction) },
            track = { SliderDefaults.Track(it, trackCornerSize = 12.dp, modifier = Modifier.height(40.dp)) },
        )
        Text(
            value, Modifier.widthIn(min = 44.dp).clearAndSetSemantics {},
            style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.End,
        )
    }
}

/** 开关立即切换；连接完成前用加载动画代替图标。 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Cast(cast: CastState, avOffset: Int, onChange: (Boolean) -> Unit, onAvOffset: (Int) -> Unit) {
    val body = when (cast) {
        CastState.OFF -> R.string.cast_off_body
        CastState.STARTING -> R.string.cast_starting_body
        CastState.ON -> R.string.cast_on_body
    }
    val on = cast == CastState.ON
    Column(Modifier.fillMaxWidth()) {
        SwitchRow(0, if (on) 2 else 1, R.string.cast, body, cast != CastState.OFF, onChange) {
            if (cast == CastState.STARTING) LoadingIndicator(Modifier.size(32.dp))
            else Icon(painterResource(R.drawable.ic_cast), null, Modifier.size(24.dp))
        }
        AnimatedVisibility(on) { AvOffset(avOffset, onAvOffset) }
    }
}

/** 拖动时只更新数字，松手后才重新对齐，避免声音反复跳变。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AvOffset(saved: Int, onChange: (Int) -> Unit) {
    val slider = remember { SliderState(saved.toFloat(), 29, -150f..150f) }
    val value = (slider.value / 10).roundToInt() * 10
    val text = when {
        value < 0 -> stringResource(R.string.av_earlier, -value)
        value > 0 -> stringResource(R.string.av_later, value)
        else -> stringResource(R.string.av_zero)
    }
    val label = stringResource(R.string.av_offset)
    Surface(
        Modifier.padding(top = ListItemDefaults.SegmentedGap).fillMaxWidth(),
        shape = ListItemDefaults.segmentedShapes(1, 2).shape, color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(Modifier.clearAndSetSemantics {}) {
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Slider(
                state = slider,
                onValueChange = { slider.value = it },
                onValueChangeFinished = { onChange((slider.value / 10).roundToInt() * 10) },
                modifier = Modifier.semantics { contentDescription = label; stateDescription = text },
                track = { SliderDefaults.CenteredTrack(it) },
            )
        }
    }
}

private fun time(ms: Long) = (ms / 1000).let { "%d:%02d".format(it / 60, it % 60) }
