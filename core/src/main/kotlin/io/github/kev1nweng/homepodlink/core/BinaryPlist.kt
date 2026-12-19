package io.github.kev1nweng.homepodlink.core

import java.io.ByteArrayOutputStream

/** AirPlay 所需的二进制 plist 子集：dict、array、string、data、整数、实数、布尔。 */
internal object BinaryPlist {
    private val MAGIC = "bplist00".toByteArray()

    fun encode(root: Any): ByteArray {
        val objects = ArrayList<Any>()
        val children = ArrayList<IntArray>()
        fun add(value: Any): Int {
            val index = objects.size
            objects += value; children += IntArray(0)
            when (value) {
                is Map<*, *> -> children[index] =
                    (value.keys.map { add(it!!) } + value.values.map { add(it!!) }).toIntArray()
                is List<*> -> children[index] = value.map { add(it!!) }.toIntArray()
            }
            return index
        }
        add(root)
        val refSize = if (objects.size < 256) 1 else 2
        val out = ByteArrayOutputStream()
        fun be(v: Long, n: Int) { for (k in n - 1 downTo 0) out.write((v ushr (8 * k)).toInt() and 0xff) }
        fun int(v: Long) = when (v) {
            in 0..0xff -> { out.write(0x10); be(v, 1) }
            in 0..0xffff -> { out.write(0x11); be(v, 2) }
            in 0..0xffffffffL -> { out.write(0x12); be(v, 4) }
            else -> { out.write(0x13); be(v, 8) }
        }
        fun marker(type: Int, size: Int) {
            if (size < 15) out.write(type or size) else { out.write(type or 15); int(size.toLong()) }
        }
        out.write(MAGIC)
        val offsets = IntArray(objects.size)
        objects.forEachIndexed { i, v ->
            offsets[i] = out.size()
            when (v) {
                is Boolean -> out.write(if (v) 0x09 else 0x08)
                is Int -> int(v.toLong())
                is Long -> int(v)
                is String ->
                    if (v.all { it.code < 128 }) { marker(0x50, v.length); out.write(v.toByteArray(Charsets.US_ASCII)) }
                    else { marker(0x60, v.length); out.write(v.toByteArray(Charsets.UTF_16BE)) }
                is ByteArray -> { marker(0x40, v.size); out.write(v) }
                is Map<*, *> -> { marker(0xd0, v.size); children[i].forEach { be(it.toLong(), refSize) } }
                is List<*> -> { marker(0xa0, v.size); children[i].forEach { be(it.toLong(), refSize) } }
                else -> error("unsupported plist type ${v::class}")
            }
        }
        val table = out.size()
        offsets.forEach { be(it.toLong(), 4) }
        be(0, 6); be(4, 1); be(refSize.toLong(), 1)
        be(objects.size.toLong(), 8); be(0, 8); be(table.toLong(), 8)
        return out.toByteArray()
    }

    fun decode(data: ByteArray): Any? {
        require(data.size >= 40 && data.copyOf(6).contentEquals(MAGIC.copyOf(6))) { "not a binary plist" }
        fun be(at: Int, n: Int): Long {
            var v = 0L
            for (k in 0 until n) v = (v shl 8) or (data[at + k].toLong() and 0xff)
            return v
        }
        val trailer = data.size - 32
        val offsetSize = be(trailer + 6, 1).toInt()
        val refSize = be(trailer + 7, 1).toInt()
        val count = be(trailer + 8, 8).toInt()
        val table = be(trailer + 24, 8).toInt()
        fun read(index: Int, depth: Int): Any? {
            require(index in 0 until count && depth < 64) { "bad plist reference" }
            var at = be(table + index * offsetSize, offsetSize).toInt()
            val marker = data[at++].toInt() and 0xff
            var size = marker and 15
            val type = marker shr 4
            if (type >= 4 && type != 8 && size == 15) {
                val n = 1 shl (data[at++].toInt() and 15)
                size = be(at, n).toInt(); at += n
            }
            fun ref(k: Int) = read(be(at + k * refSize, refSize).toInt(), depth + 1)
            return when (type) {
                0 -> when (size) { 8 -> false; 9 -> true; else -> null }
                1 -> (1 shl size).let { if (it > 8) be(at + it - 8, 8) else be(at, it) }
                2 -> if (size == 2) Float.fromBits(be(at, 4).toInt()).toDouble() else Double.fromBits(be(at, 8))
                3 -> Double.fromBits(be(at, 8))
                4 -> data.copyOfRange(at, at + size)
                5 -> String(data, at, size, Charsets.US_ASCII)
                6 -> String(data, at, size * 2, Charsets.UTF_16BE)
                0xa -> List(size) { ref(it) }
                0xd -> (0 until size).associate { ref(it) as String to ref(size + it) }
                else -> null
            }
        }
        return read(be(trailer + 16, 8).toInt(), 0)
    }
}
