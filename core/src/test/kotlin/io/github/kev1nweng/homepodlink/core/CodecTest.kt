package io.github.kev1nweng.homepodlink.core

import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger

class CodecTest {
    @Test fun plistRoundTrip() {
        val value = mapOf("a" to true, "n" to 0x1234567890L, "s" to "客厅音箱", "long" to "x".repeat(300),
            "list" to listOf(mapOf("type" to 130L), "y"), "d" to ByteArray(70000) { it.toByte() })
        val back = BinaryPlist.decode(BinaryPlist.encode(value)) as Map<*, *>
        assertEquals(value - "d", back - "d")
        assertArrayEquals(value["d"] as ByteArray, back["d"] as ByteArray)
    }

    @Test fun protobufRoundTripAndMerge() {
        val a = Pb.parse(Pb.build(1 to "old", 14 to 249.5, 39 to 1f, 8 to -5, 19 to true))
        assertEquals(249.5, a.double(14)!!, 0.0); assertEquals(1f, a.float(39)!!, 0f)
        assertEquals(-5, a.int(8)); assertTrue(a.bool(19))
        val merged = a.mergedWith(Pb.parse(Pb.build(1 to "new")))
        assertEquals("new", merged.string(1)); assertEquals(249.5, merged.double(14)!!, 0.0)
    }

    @Test(expected = IllegalArgumentException::class) fun rejectsTruncatedProtobuf() { Pb.parse(byteArrayOf(0x0a, 0x7f, 1)) }

    @Test fun tlvSplitsLongValues() {
        val key = ByteArray(384) { it.toByte() }
        val encoded = Tlv8.encode(6 to byteArrayOf(3), 3 to key)
        assertEquals(3 + 2 + 255 + 2 + 129, encoded.size)
        assertArrayEquals(key, Tlv8.decode(encoded)[3])
    }

    @Test fun srpMatchesServer() {
        val n = SrpClient.N; val g = SrpClient.G
        with(SrpClient.Companion) {
            val salt = ByteArray(16) { (it + 1).toByte() }
            val x = int(sha512(salt, sha512("Pair-Setup:3939".toByteArray())))
            val v = g.modPow(x, n); val b = BigInteger(256, random)
            val k = int(sha512(n.bytes(), g.padded()))
            val pub = k.multiply(v).add(g.modPow(b, n)).mod(n)
            val client = SrpClient(salt, pub.bytes(), "3939")
            val a = int(client.publicKey); val u = int(sha512(a.padded(), pub.padded()))
            assertArrayEquals(sha512(a.multiply(v.modPow(u, n)).modPow(b, n).bytes()), client.sessionKey)
        }
    }

    @Test fun hapFramesRoundTrip() {
        val k1 = ByteArray(32) { 1 }; val k2 = ByteArray(32) { 2 }
        val out = HapSession(SecureKeys(k1, k2)); val inn = HapSession(SecureKeys(k2, k1))
        val data = ByteArray(2500) { it.toByte() }; val wire = out.encrypt(data)
        var i = 0; var plain = ByteArray(0)
        while (i < wire.size) {
            val len = wire.copyOfRange(i, i + 2)
            val size = (len[0].toInt() and 255) or ((len[1].toInt() and 255) shl 8)
            plain += inn.decryptFrame(len, wire.copyOfRange(i + 2, i + 18 + size)); i += 18 + size
        }
        assertArrayEquals(data, plain)
    }

    @Test fun artworkTemplate() {
        assertEquals("https://a/600x600bb.jpg", HomePodClient.artworkUrl("https://a/{w}x{h}{c}.{f}"))
        assertNull(HomePodClient.artworkUrl("local-id"))
    }

    @Test fun ringSwapsBytesWrapsAndLimitsBacklog() {
        val ring = PcmRing(44100)
        val out = ByteArray(352 * 4)
        ring.read(out); assertTrue(out.all { it == 0.toByte() }); assertEquals(0, ring.silentFrames)
        var next = 0; var expect = 0
        fun chunk(n: Int) = ByteArray(n * 4) { val f = next + it / 4; (if (it % 2 == 0) f else f shr 8).toByte() }.also { next = (next + n) and 0xffff }
        ring.write(chunk(PcmRing.TARGET), 0, PcmRing.TARGET * 4)
        repeat(400) { // 超过 1 秒，覆盖回绕
            ring.write(chunk(352), 0, 352 * 4); ring.read(out)
            for (f in 0 until 352) {
                assertEquals(expect, ((out[f * 4].toInt() and 255) shl 8) or (out[f * 4 + 1].toInt() and 255)); expect = (expect + 1) and 0xffff
            }
        }
        assertEquals(PcmRing.TARGET, ring.size)
        ring.write(ByteArray(PcmRing.HIGH * 4), 0, PcmRing.HIGH * 4)
        assertEquals(PcmRing.TARGET, ring.size); assertEquals(PcmRing.HIGH.toLong(), ring.droppedFrames)
    }

    @Test fun pendingCommandHoldsUntilConfirmed() {
        val before = NowPlaying(PlayState.PLAYING, "a", "A", durationMs = 200_000, positionMs = 10_000, positionAt = 1_000, rate = 1f)
        val pause = Pending(Command.PAUSE, before, null, now = 6_000)
        assertEquals(PlayState.PAUSED, pause.shown.state); assertEquals(15_000, pause.shown.positionNow(99_000))
        assertTrue(!pause.settledBy(before)); assertTrue(pause.settledBy(before.copy(state = PlayState.PAUSED)))
        val seek = Pending(Command.SEEK, before, 60_000, now = 6_000)
        assertEquals(61_000, seek.shown.positionNow(7_000)); assertTrue(!seek.settledBy(before)); assertTrue(seek.settledBy(before.copy(positionAt = 6_100)))
        val next = Pending(Command.NEXT, before, null, now = 6_000)
        assertTrue(next.isSkip); assertEquals(0, next.shown.positionNow(9_000)); assertTrue(!next.settledBy(before))
        assertTrue(next.settledBy(before.copy(itemId = "b", title = "B"))); assertTrue(next.settledBy(before.copy(positionMs = 0, positionAt = 6_200)))
    }
}
