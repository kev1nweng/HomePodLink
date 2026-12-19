package io.github.kev1nweng.homepodlink.core

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal val random = SecureRandom()

internal fun hkdfSha512(salt: String, info: String, secret: ByteArray): ByteArray {
    fun hmac(key: ByteArray, data: ByteArray) =
        Mac.getInstance("HmacSHA512").run { init(SecretKeySpec(key, "HmacSHA512")); doFinal(data) }
    val prk = hmac(salt.toByteArray(), secret)
    return hmac(prk, info.toByteArray() + 1.toByte()).copyOf(32)
}

/** ChaCha20-Poly1305 的名称在 JVM 和 Android (Conscrypt) 上不同。 */
internal val chachaName: String by lazy {
    listOf("ChaCha20-Poly1305", "ChaCha20/Poly1305/NoPadding").first {
        runCatching { Cipher.getInstance(it) }.isSuccess
    }
}

internal class SecureKeys(val output: ByteArray, val input: ByteArray)

/** HAP 加密分帧：[2 字节小端长度][密文][16 字节 tag]，两个方向各自计数。 */
internal class HapSession(keys: SecureKeys) {
    private val outKey = SecretKeySpec(keys.output, "ChaCha20")
    private val inKey = SecretKeySpec(keys.input, "ChaCha20")
    private var outCounter = 0L
    private var inCounter = 0L

    private fun run(mode: Int, key: SecretKeySpec, counter: Long, aad: ByteArray, data: ByteArray): ByteArray {
        val nonce = ByteArray(12)
        for (i in 0 until 8) nonce[4 + i] = (counter ushr (8 * i)).toByte()
        return Cipher.getInstance(chachaName).run {
            init(mode, key, IvParameterSpec(nonce))
            updateAAD(aad)
            doFinal(data)
        }
    }

    fun encrypt(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size + 32)
        var offset = 0
        while (offset < data.size) {
            val n = minOf(FRAME, data.size - offset)
            val length = byteArrayOf(n.toByte(), (n ushr 8).toByte())
            out.write(length)
            out.write(run(Cipher.ENCRYPT_MODE, outKey, outCounter++, length, data.copyOfRange(offset, offset + n)))
            offset += n
        }
        return out.toByteArray()
    }

    fun decryptFrame(length: ByteArray, block: ByteArray): ByteArray =
        run(Cipher.DECRYPT_MODE, inKey, inCounter++, length, block)

    private companion object { const val FRAME = 1024 }
}

/** HomeKit 使用的 SRP-6a（3072 位、SHA-512）客户端。 */
internal class SrpClient(private val salt: ByteArray, serverPublic: ByteArray, pin: String, a: BigInteger = BigInteger(256, random)) {
    private val b = BigInteger(1, serverPublic)
    private val clientPublic = G.modPow(a, N)
    val publicKey: ByteArray = clientPublic.bytes()
    val sessionKey: ByteArray
    val proof: ByteArray

    init {
        require(b.mod(N).signum() != 0) { "invalid server public key" }
        val k = int(sha512(N.bytes(), G.padded()))
        val u = int(sha512(clientPublic.padded(), b.padded()))
        val x = int(sha512(salt, sha512("Pair-Setup:$pin".toByteArray())))
        val s = b.subtract(k.multiply(G.modPow(x, N))).mod(N).modPow(a.add(u.multiply(x)), N)
        sessionKey = sha512(s.bytes())
        val hn = sha512(N.bytes())
        val hg = sha512(G.bytes())
        val xored = ByteArray(hn.size) { (hn[it].toInt() xor hg[it].toInt()).toByte() }
        // pyatv 把异或结果当整数处理，会丢弃前导零；两者均为常量，首字节非零时等价。
        proof = sha512(xored, sha512("Pair-Setup".toByteArray()), salt, publicKey, b.bytes(), sessionKey)
    }

    fun expectedServerProof(): ByteArray = sha512(publicKey, proof, sessionKey)

    internal companion object {
        val N = BigInteger("FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3BE39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF", 16)
        val G: BigInteger = BigInteger.valueOf(5)
        fun sha512(vararg parts: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-512").run { parts.forEach(::update); digest() }
        fun int(bytes: ByteArray) = BigInteger(1, bytes)
        fun BigInteger.bytes(): ByteArray =
            toByteArray().let { if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
        fun BigInteger.padded(): ByteArray = bytes().let { ByteArray(384 - it.size) + it }
    }
}

internal object Tlv8 {
    const val METHOD = 0; const val SALT = 2; const val PUBLIC_KEY = 3; const val PROOF = 4
    const val STATE = 6; const val ERROR = 7; const val FLAGS = 0x13

    fun encode(vararg items: Pair<Int, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((tag, value) in items) {
            var offset = 0
            do {
                val n = minOf(255, value.size - offset)
                out.write(tag); out.write(n); out.write(value, offset, n)
                offset += n
            } while (offset < value.size)
        }
        return out.toByteArray()
    }

    fun decode(data: ByteArray): Map<Int, ByteArray> {
        val result = LinkedHashMap<Int, ByteArray>()
        var i = 0
        while (i + 2 <= data.size) {
            val tag = data[i].toInt() and 0xff
            val n = data[i + 1].toInt() and 0xff
            require(i + 2 + n <= data.size) { "truncated TLV" }
            result[tag] = (result[tag] ?: ByteArray(0)) + data.copyOfRange(i + 2, i + 2 + n)
            i += 2 + n
        }
        return result
    }
}
