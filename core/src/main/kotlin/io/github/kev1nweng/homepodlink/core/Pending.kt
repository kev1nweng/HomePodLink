package io.github.kev1nweng.homepodlink.core

/** 乐观更新：指令发出后立即显示 [shown]，直到真实状态确认、失败或超时。 */
class Pending(val command: Command, private val before: NowPlaying, positionMs: Long?, private val now: Long = System.currentTimeMillis()) {
    private val target = when (command) {
        Command.PLAY -> PlayState.PLAYING
        Command.PAUSE -> PlayState.PAUSED
        Command.TOGGLE -> if (before.state == PlayState.PLAYING) PlayState.PAUSED else PlayState.PLAYING
        else -> null
    }
    val isSkip get() = command == Command.NEXT || command == Command.PREVIOUS

    val shown: NowPlaying = before.copy(
        state = target ?: before.state,
        positionMs = when { isSkip -> 0; positionMs != null -> positionMs; else -> before.positionNow(now) },
        positionAt = now,
        // 切歌时停在开头，等新曲目到来；播放时恢复正常速率。
        rate = when { isSkip -> 0f; target == PlayState.PLAYING -> 1f; target == PlayState.PAUSED -> 0f; else -> before.rate },
    )

    fun settledBy(actual: NowPlaying): Boolean = when {
        target != null -> actual.state == target
        isSkip -> actual.title != before.title || actual.itemId != before.itemId || (actual.positionAt >= now && actual.positionMs < RESTART_MS)
        else -> actual.positionAt >= now
    }

    private companion object { const val RESTART_MS = 3000 }
}
