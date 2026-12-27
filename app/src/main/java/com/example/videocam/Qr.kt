package com.example.videocam

/** A small QR code maker (version 3, 29 x 29, up to 53 bytes), enough for the monitor link. */
object Qr {
    const val SIZE = 29

    fun encode(text: String): Array<BooleanArray>? {
        val bytes = text.toByteArray()
        if (bytes.size > 53) return null
        val bits = ArrayList<Int>()
        fun put(v: Int, n: Int) { for (i in n - 1 downTo 0) bits.add(v shr i and 1) }
        put(4, 4); put(bytes.size, 8); bytes.forEach { put(it.toInt() and 255, 8) }
        put(0, minOf(4, 440 - bits.size))
        while (bits.size % 8 != 0) bits.add(0)
        var pad = 0
        while (bits.size < 440) put(if (pad++ % 2 == 0) 0xEC else 0x11, 8)
        val data = IntArray(55) { i -> (0..7).fold(0) { a, k -> a * 2 + bits[i * 8 + k] } }

        // Reed-Solomon: 15 check bytes over GF(256)
        fun mul(a: Int, b: Int): Int {
            var x = a; var y = b; var r = 0
            while (y > 0) { if (y and 1 == 1) r = r xor x; x = x shl 1; if (x > 255) x = x xor 0x11D; y = y shr 1 }
            return r
        }
        var gen = intArrayOf(1)
        var root = 1
        repeat(15) {
            val next = IntArray(gen.size + 1)
            for (i in gen.indices) { next[i] = next[i] xor gen[i]; next[i + 1] = next[i + 1] xor mul(gen[i], root) }
            gen = next
            root = mul(root, 2)
        }
        val rem = IntArray(15)
        for (d in data) {
            val f = d xor rem[0]
            for (i in 0 until 14) rem[i] = rem[i + 1]
            rem[14] = 0
            for (i in 0 until 15) rem[i] = rem[i] xor mul(gen[i + 1], f)
        }
        val words = data + rem

        val dark = Array(SIZE) { BooleanArray(SIZE) }
        val fixed = Array(SIZE) { BooleanArray(SIZE) }
        fun set(x: Int, y: Int, v: Boolean) { if (x in 0 until SIZE && y in 0 until SIZE) { dark[y][x] = v; fixed[y][x] = true } }
        for ((cx, cy) in listOf(3 to 3, SIZE - 4 to 3, 3 to SIZE - 4)) for (dy in -4..4) for (dx in -4..4) {
            val d = maxOf(Math.abs(dx), Math.abs(dy))
            set(cx + dx, cy + dy, d != 2 && d != 4)
        }
        for (dy in -2..2) for (dx in -2..2) set(22 + dx, 22 + dy, maxOf(Math.abs(dx), Math.abs(dy)) != 1)
        for (i in 8 until SIZE - 8) { set(i, 6, i % 2 == 0); set(6, i, i % 2 == 0) }
        val format = 0x77C4 // error level L, mask 0
        fun bit(i: Int) = format shr i and 1 == 1
        for (i in 0..5) set(8, i, bit(i))
        set(8, 7, bit(6)); set(8, 8, bit(7)); set(7, 8, bit(8))
        for (i in 9..14) set(14 - i, 8, bit(i))
        for (i in 0..7) set(SIZE - 1 - i, 8, bit(i))
        for (i in 8..14) set(8, SIZE - 15 + i, bit(i))
        set(8, SIZE - 8, true)

        var n = 0
        var right = SIZE - 1
        while (right > 0) {
            if (right == 6) right = 5
            for (v in 0 until SIZE) for (j in 0..1) {
                val x = right - j
                val y = if ((right + 1) and 2 == 0) SIZE - 1 - v else v
                if (fixed[y][x]) continue
                val on = n < words.size * 8 && words[n / 8] shr (7 - n % 8) and 1 == 1
                n++
                dark[y][x] = on != ((x + y) % 2 == 0)
            }
            right -= 2
        }
        return dark
    }
}
