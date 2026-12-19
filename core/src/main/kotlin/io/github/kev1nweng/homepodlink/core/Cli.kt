package io.github.kev1nweng.homepodlink.core

/** 在电脑上直接验证协议：`cli <host> <port> [info|watch|play|pause|next|prev|vol N|seek N]` */
fun main(args: Array<String>) {
    if (args.getOrNull(2) == "cast") return castTest(args)
    val start = System.nanoTime()
    fun log(s: String) = println("[%6.2fs] %s".format((System.nanoTime() - start) / 1e9, s))
    var latest = NowPlaying()
    val client = HomePodClient(args[0], args[1].toInt(), "HomePodLink", object : HomePodClient.Listener {
        override fun onNowPlaying(state: NowPlaying) {
            latest = state
            log("${state.state} ${state.title} / ${state.artist} ${state.positionNow() / 1000}/${(state.durationMs ?: 0) / 1000}s rate=${state.rate} app=${state.appName} cmds=${state.commands.sorted()}")
        }
        override fun onVolume(volume: Float) = log("volume=${"%.3f".format(volume)}")
        override fun onDisconnected(error: Throwable?) = log("disconnected: $error")
    })
    client.use {
        it.connect(); log("connected")
        Thread.sleep(1000)
        when (val action = args.getOrElse(2) { "info" }) {
            "info" -> {
                log("artwork url=${latest.artworkUrl}")
                log("artwork over MRP: ${it.artwork()?.size} bytes")
            }
            "watch" -> Thread.sleep((args.getOrNull(3)?.toLong() ?: 20) * 1000)
            "play" -> it.command(Command.PLAY)
            "pause" -> it.command(Command.PAUSE)
            "next" -> it.command(Command.NEXT)
            "prev" -> it.command(Command.PREVIOUS)
            "seek" -> it.command(Command.SEEK, args[3].toDouble())
            "vol" -> it.setVolume(args[3].toFloat() / 100)
            else -> error("unknown action $action")
        }
        Thread.sleep(1500)
    }
}

/** `cli <host> <port> cast <秒> <音量 0-100> [silence|tone] [延迟毫秒] [中途改为的延迟]` */
private fun castTest(args: Array<String>) {
    val seconds = args[3].toInt()
    val tone = args.getOrNull(5) == "tone"
    val cast = AudioCast(args[0], args[1].toInt(), "HomePodLink", args.getOrNull(6)?.toInt() ?: AudioCast.DEFAULT_LATENCY_MS, listener = object : AudioCast.Listener {
        override fun onRemoteCommand(command: Command) = println("remote command $command")
        override fun onStopped(error: Throwable?) = println("stopped: $error")
    })
    cast.use {
        val t = System.nanoTime()
        it.start(args[4].toFloat() / 100)
        println("started in ${(System.nanoTime() - t) / 1_000_000} ms")
        it.setMetadata("投放测试", "HomePodLink", null)
        it.setProgress(0, seconds * 1000L)
        val chunk = ByteArray(441 * 4)
        var frame = 0L
        val begin = System.nanoTime()
        while (frame < seconds * 44100L) {
            for (i in 0 until 441) {
                val v = if (tone) (2500 * Math.sin(2 * Math.PI * 440 * (frame + i) / 44100)).toInt() else 0
                for (c in 0..1) { chunk[i * 4 + c * 2] = v.toByte(); chunk[i * 4 + c * 2 + 1] = (v shr 8).toByte() }
            }
            it.write(chunk, 0, chunk.size)
            frame += 441
            args.getOrNull(7)?.toInt()?.let { l -> if (frame == 441L * (seconds * 50)) { it.latencyMs = l; println("latency -> $l") } }
            val wait = begin + frame * 1_000_000_000L / 44100 - System.nanoTime()
            if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
        }
        with(it.stats) { println("packets=$packets silent=$silentFrames dropped=$droppedFrames resent=$resent late=${lateMaxMs}ms buffered=${bufferedMs}ms") }
    }
}
