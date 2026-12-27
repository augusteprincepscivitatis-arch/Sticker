package dev.gifstickers.app.core

import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Writes an optimised, looping GIF89a with one global palette.
 *
 * Frames come in as palette-index arrays (size x size). Each frame is stored as the
 * smallest rectangle that differs from what's already on screen, with unchanged pixels
 * inside it made transparent so they compress to almost nothing. When pixels have to turn
 * transparent, the previous frame is marked "restore to background" over a rectangle that
 * covers them. A frame is written once the next one is known, because its disposal depends
 * on what comes after it.
 */
class GifWriter(private val size: Int, palette: IntArray) {
    private val out = ByteArrayOutputStream(1 shl 16)
    private val colorBits: Int
    /** Index reserved for "transparent / keep what's there". */
    val transparent: Int = palette.size
    private val lzw = LzwEncoder()

    private var pending: ByteArray? = null
    private var pendingStartMs = 0L
    private var pendingEndMs = 0L
    private var base = ByteArray(size * size).also { it.fill(palette.size.toByte()) }
    private var first = true
    private var timeMs = 0L
    var frameCount = 0
        private set

    init {
        require(palette.size in 1..255)
        var bits = 1
        while ((1 shl bits) < palette.size + 1) bits++
        colorBits = bits
        // header + logical screen
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))
        u16(size); u16(size)
        out.write(0x80 or 0x70 or (colorBits - 1)) // global table, 8-bit colour resolution
        out.write(transparent) // background colour index
        out.write(0)
        val table = ByteArray(3 * (1 shl colorBits))
        for ((i, c) in palette.withIndex()) {
            table[3 * i] = (c shr 16).toByte()
            table[3 * i + 1] = (c shr 8).toByte()
            table[3 * i + 2] = c.toByte()
        }
        out.write(table)
        // NETSCAPE2.0: loop forever
        out.write(byteArrayOf(0x21, 0xFF.toByte(), 0x0B))
        out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(3, 1, 0, 0, 0))
    }

    /** Adds a frame; the writer keeps [indices], so pass a fresh array each time. */
    fun add(indices: ByteArray, durationMs: Int) {
        val start = timeMs
        timeMs += durationMs
        val p = pending
        if (p != null && p.contentEquals(indices)) {
            pendingEndMs = timeMs // identical frame: just show the previous one longer
            return
        }
        if (p != null) flush(indices)
        pending = indices
        pendingStartMs = start
        pendingEndMs = timeMs
    }

    fun finish(): ByteArray {
        if (pending != null) flush(null)
        out.write(0x3B)
        return out.toByteArray()
    }

    private fun flush(next: ByteArray?) {
        val cur = pending!!
        val t = transparent.toByte()
        val n = size * size

        // what has to change from the current screen, and what has to vanish before `next`
        var x0 = size; var y0 = size; var x1 = -1; var y1 = -1
        if (first) {
            x0 = 0; y0 = 0; x1 = size - 1; y1 = size - 1
        } else {
            for (i in 0 until n) if (cur[i] != base[i]) {
                val x = i % size; val y = i / size
                if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
            }
        }
        var dispose = 1
        if (next == null) {
            dispose = 2
        } else {
            var cx0 = size; var cy0 = size; var cx1 = -1; var cy1 = -1
            for (i in 0 until n) if (next[i] == t && cur[i] != t) {
                val x = i % size; val y = i / size
                if (x < cx0) cx0 = x; if (x > cx1) cx1 = x; if (y < cy0) cy0 = y; if (y > cy1) cy1 = y
            }
            if (cx1 >= 0) {
                dispose = 2
                x0 = minOf(x0, cx0); y0 = minOf(y0, cy0); x1 = maxOf(x1, cx1); y1 = maxOf(y1, cy1)
            }
        }
        if (x1 < 0) { x0 = 0; y0 = 0; x1 = 0; y1 = 0 } // nothing changed: a 1x1 transparent update

        val w = x1 - x0 + 1
        val h = y1 - y0 + 1
        val px = ByteArray(w * h)
        for (y in 0 until h) {
            val row = (y0 + y) * size + x0
            for (x in 0 until w) {
                val i = row + x
                px[y * w + x] = if (!first && cur[i] == base[i]) t else cur[i]
            }
        }

        // delays in 1/100 s, rounded on the running clock so errors don't add up; >= 2 because
        // browsers and apps turn 0 or 1 into 100 ms
        val cs = maxOf(2, (pendingEndMs / 10.0).roundToInt() - (pendingStartMs / 10.0).roundToInt())

        out.write(byteArrayOf(0x21, 0xF9.toByte(), 4))
        out.write((dispose shl 2) or 1) // disposal, transparency on
        u16(cs)
        out.write(transparent)
        out.write(0)

        out.write(0x2C)
        u16(x0); u16(y0); u16(w); u16(h)
        out.write(0) // no local table, not interlaced
        lzw.encode(px, maxOf(2, colorBits), out)
        frameCount++

        // screen state after this frame and its disposal
        base = cur.copyOf()
        if (dispose == 2) for (y in y0..y1) base.fill(t, y * size + x0, y * size + x1 + 1)
        first = false
    }

    private fun u16(v: Int) {
        out.write(v and 0xFF)
        out.write((v shr 8) and 0xFF)
    }
}

/** GIF-flavoured LZW (variable code width up to 12 bits, clear code when the table fills). */
class LzwEncoder {
    private val hashKeys = IntArray(HSIZE)
    private val hashCodes = IntArray(HSIZE)
    private val block = ByteArray(256)
    private var blockLen = 0
    private var acc = 0
    private var accBits = 0
    private var nBits = 0
    private var maxCode = 0
    private var initBits = 0
    private var clearFlag = false
    private var freeEnt = 0
    private var clearCode = 0
    private lateinit var sink: ByteArrayOutputStream

    fun encode(pixels: ByteArray, minCodeSize: Int, out: ByteArrayOutputStream) {
        sink = out
        out.write(minCodeSize)
        initBits = minCodeSize + 1
        nBits = initBits
        maxCode = (1 shl nBits) - 1
        clearCode = 1 shl minCodeSize
        val eof = clearCode + 1
        freeEnt = clearCode + 2
        clearFlag = false
        acc = 0; accBits = 0; blockLen = 0
        hashKeys.fill(-1)

        output(clearCode)
        var ent = pixels[0].toInt() and 0xFF
        for (i in 1 until pixels.size) {
            val c = pixels[i].toInt() and 0xFF
            val key = (ent shl 8) or c
            var h = ((key * -0x61c88647) ushr 18) and (HSIZE - 1) // Fibonacci hash
            var found = -1
            while (true) {
                val k = hashKeys[h]
                if (k == -1) break
                if (k == key) { found = hashCodes[h]; break }
                h = (h + 1) and (HSIZE - 1)
            }
            if (found >= 0) {
                ent = found
                continue
            }
            output(ent)
            ent = c
            if (freeEnt < MAX_CODES) {
                hashKeys[h] = key
                hashCodes[h] = freeEnt++
            } else {
                // table full: start over
                hashKeys.fill(-1)
                freeEnt = clearCode + 2
                clearFlag = true
                output(clearCode)
            }
        }
        output(ent)
        output(eof)
        while (accBits > 0) {
            addByte(acc and 0xFF)
            acc = acc ushr 8
            accBits = maxOf(0, accBits - 8)
        }
        flushBlock()
        out.write(0) // block terminator
    }

    private fun output(code: Int) {
        acc = acc or (code shl accBits)
        accBits += nBits
        while (accBits >= 8) {
            addByte(acc and 0xFF)
            acc = acc ushr 8
            accBits -= 8
        }
        // same width rules as the decoder side (and as every GIF encoder since compress)
        if (freeEnt > maxCode || clearFlag) {
            if (clearFlag) {
                nBits = initBits
                maxCode = (1 shl nBits) - 1
                clearFlag = false
            } else {
                nBits++
                maxCode = if (nBits == 12) MAX_CODES else (1 shl nBits) - 1
            }
        }
    }

    private fun addByte(b: Int) {
        block[blockLen++] = b.toByte()
        if (blockLen == 255) flushBlock()
    }

    private fun flushBlock() {
        if (blockLen > 0) {
            sink.write(blockLen)
            sink.write(block, 0, blockLen)
            blockLen = 0
        }
    }

    companion object {
        private const val MAX_CODES = 4096
        private const val HSIZE = 8192
    }
}
