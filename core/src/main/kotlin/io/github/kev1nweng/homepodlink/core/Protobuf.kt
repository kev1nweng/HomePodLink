package io.github.kev1nweng.homepodlink.core

import java.io.ByteArrayOutputStream

/**
 * 极简 protobuf 线格式读写。只按字段号访问，未知字段原样忽略，
 * 因此 Apple 新增字段不会导致解析失败。
 */
class Pb private constructor(private val fields: Map<Int, List<Any>>) {
    fun has(n: Int) = fields.containsKey(n)
    private fun last(n: Int): Any? = fields[n]?.lastOrNull()
    fun long(n: Int): Long? = last(n) as? Long
    fun int(n: Int): Int? = long(n)?.toInt()
    fun bool(n: Int): Boolean = long(n)?.let { it != 0L } ?: false
    fun double(n: Int): Double? = long(n)?.let(Double::fromBits)
    fun float(n: Int): Float? = int(n)?.let(Float::fromBits)
    fun bytes(n: Int): ByteArray? = last(n) as? ByteArray
    fun string(n: Int): String? = bytes(n)?.toString(Charsets.UTF_8)
    fun msg(n: Int): Pb? = bytes(n)?.let(::parse)
    fun msgs(n: Int): List<Pb> = fields[n].orEmpty().filterIsInstance<ByteArray>().map(::parse)

    /** 等价于 MergeFrom（标量以新值覆盖）。 */
    fun mergedWith(other: Pb) = Pb(fields + other.fields)

    companion object {
        val EMPTY = Pb(emptyMap())

        fun parse(data: ByteArray): Pb {
            val out = LinkedHashMap<Int, MutableList<Any>>()
            var i = 0
            fun varint(): Long {
                var result = 0L; var shift = 0
                while (true) {
                    require(i < data.size && shift < 70) { "bad varint" }
                    val b = data[i++].toInt()
                    result = result or ((b and 0x7f).toLong() shl shift)
                    if (b and 0x80 == 0) return result
                    shift += 7
                }
            }
            fun fixed(n: Int): Long {
                require(i + n <= data.size) { "truncated field" }
                var v = 0L
                for (k in 0 until n) v = v or ((data[i + k].toLong() and 0xff) shl (8 * k))
                i += n
                return v
            }
            while (i < data.size) {
                val key = varint()
                val value: Any = when ((key and 7).toInt()) {
                    0 -> varint()
                    1 -> fixed(8)
                    5 -> fixed(4)
                    2 -> {
                        val n = varint()
                        require(n >= 0 && i + n <= data.size) { "truncated field" }
                        data.copyOfRange(i, i + n.toInt()).also { i += n.toInt() }
                    }
                    else -> error("unsupported wire type ${key and 7}")
                }
                out.getOrPut((key ushr 3).toInt()) { ArrayList(1) }.add(value)
            }
            return Pb(out)
        }

        fun writeVarint(out: ByteArrayOutputStream, value: Long) {
            var v = value
            while (v and 0x7fL.inv() != 0L) { out.write(((v and 0x7f) or 0x80).toInt()); v = v ushr 7 }
            out.write(v.toInt())
        }

        /** 值可为 Int/Long/Boolean/String/ByteArray/Float/Double。 */
        fun build(vararg items: Pair<Int, Any?>): ByteArray {
            val out = ByteArrayOutputStream()
            fun key(n: Int, type: Int) = writeVarint(out, (n.toLong() shl 3) or type.toLong())
            fun fixed(bits: Long, n: Int) { for (k in 0 until n) out.write((bits ushr (8 * k)).toInt() and 0xff) }
            for ((n, v) in items) when (v) {
                null -> {}
                is Boolean -> { key(n, 0); writeVarint(out, if (v) 1 else 0) }
                is Int -> { key(n, 0); writeVarint(out, v.toLong()) }
                is Long -> { key(n, 0); writeVarint(out, v) }
                is Float -> { key(n, 5); fixed(v.toRawBits().toLong() and 0xffffffffL, 4) }
                is Double -> { key(n, 1); fixed(v.toRawBits(), 8) }
                is String -> v.toByteArray().let { key(n, 2); writeVarint(out, it.size.toLong()); out.write(it) }
                is ByteArray -> { key(n, 2); writeVarint(out, v.size.toLong()); out.write(v) }
                else -> error("unsupported type ${v::class}")
            }
            return out.toByteArray()
        }
    }
}
