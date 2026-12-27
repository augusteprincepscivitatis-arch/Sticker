package dev.gifstickers.app.core

/**
 * Small, dependency-free GIF decoder.
 *
 * Construction parses the block structure (sizes, delays, disposal) without decoding pixels.
 * [decode] then walks the frames in order and hands out the fully composited canvas for
 * each one, the way a browser would show it (disposal methods, transparency, interlacing).
 */
class GifDecoder(private val data: ByteArray) {

    class Frame(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        /** Delay in ms, already normalised: 0 or 10 ms becomes 100 ms like in browsers. */
        val delayMs: Int,
        val disposal: Int,
        val transparentIndex: Int,
        val interlaced: Boolean,
        internal val colorTableOffset: Int,
        internal val colorTableSize: Int,
        internal val dataOffset: Int,
    )

    val width: Int
    val height: Int
    val frames: List<Frame>
    val totalDurationMs: Long get() = frames.sumOf { it.delayMs.toLong() }

    init {
        if (data.size < 13 || data[0] != 'G'.code.toByte() || data[1] != 'I'.code.toByte() ||
            data[2] != 'F'.code.toByte() || data[3] != '8'.code.toByte()
        ) {
            throw GifFormatException("Not a GIF file")
        }
        val logicalW = u16(6)
        val logicalH = u16(8)
        val packed = u8(10)
        var pos = 13
        var gctOffset = -1
        var gctSize = 0
        if ((packed and 0x80) != 0) {
            gctOffset = pos
            gctSize = 2 shl (packed and 7)
            pos += 3 * gctSize
        }

        val list = ArrayList<Frame>()
        var delayCs = 0
        var disposal = 0
        var transparent = -1
        loop@ while (pos < data.size) {
            when (u8(pos++)) {
                0x21 -> {
                    if (pos >= data.size) break@loop
                    val label = u8(pos++)
                    if (label == 0xF9 && pos + 4 < data.size && u8(pos) >= 4) {
                        val p = u8(pos + 1)
                        disposal = (p shr 2) and 7
                        delayCs = u16(pos + 2)
                        transparent = if ((p and 1) != 0) u8(pos + 4) else -1
                    }
                    pos = skipSubBlocks(pos)
                }
                0x2C -> {
                    if (pos + 9 > data.size) break@loop
                    val left = u16(pos)
                    val top = u16(pos + 2)
                    val w = u16(pos + 4)
                    val h = u16(pos + 6)
                    val p = u8(pos + 8)
                    pos += 9
                    var ctOffset = gctOffset
                    var ctSize = gctSize
                    if ((p and 0x80) != 0) {
                        ctOffset = pos
                        ctSize = 2 shl (p and 7)
                        pos += 3 * ctSize
                    }
                    if (pos >= data.size) break@loop
                    val dataOffset = pos
                    pos = skipSubBlocks(pos + 1)
                    if (w > 0 && h > 0) {
                        val delay = if (delayCs <= 1) 100 else delayCs * 10
                        list.add(
                            Frame(
                                left, top, w, h, delay, disposal, transparent, (p and 0x40) != 0,
                                if (ctOffset + 3 * ctSize <= data.size) ctOffset else -1, ctSize, dataOffset
                            )
                        )
                    }
                    delayCs = 0
                    disposal = 0
                    transparent = -1
                }
                0x3B -> break@loop
                else -> break@loop // garbage after the last frame; keep what we have
            }
        }
        if (list.isEmpty()) throw GifFormatException("GIF has no frames")

        if (logicalW > 0 && logicalH > 0) {
            width = logicalW
            height = logicalH
        } else {
            width = list.maxOf { it.left + it.width }
            height = list.maxOf { it.top + it.height }
        }
        frames = list
    }

    /**
     * Decodes frames in order. [onFrame] gets the frame index and the composited ARGB canvas
     * (width * height, row-major). The array is reused, so copy what you need to keep.
     * Return false from [onFrame] to stop early.
     */
    fun decode(onFrame: (index: Int, canvas: IntArray) -> Boolean) {
        val canvas = IntArray(width * height)
        var backup: IntArray? = null
        val indices = ByteArray(frames.maxOf { it.width * it.height })
        val palette = IntArray(256)
        var paletteOffset = Int.MIN_VALUE
        val lzw = Lzw()

        for ((i, f) in frames.withIndex()) {
            if (f.disposal == 3) {
                val b = backup ?: IntArray(canvas.size).also { backup = it }
                System.arraycopy(canvas, 0, b, 0, canvas.size)
            }
            if (f.colorTableOffset != paletteOffset) {
                loadPalette(f, palette)
                paletteOffset = f.colorTableOffset
            }
            val count = lzw.decode(f.dataOffset, f.width * f.height, indices)
            drawFrame(f, indices, count, palette, canvas)

            if (!onFrame(i, canvas)) return

            when (f.disposal) {
                2 -> clearRect(f, canvas)
                3 -> backup?.let { System.arraycopy(it, 0, canvas, 0, canvas.size) }
            }
        }
    }

    private fun loadPalette(f: Frame, palette: IntArray) {
        if (f.colorTableOffset < 0) {
            // No colour table at all: fall back to a grey ramp so the file still shows something.
            for (i in 0 until 256) palette[i] = (0xFF shl 24) or (i shl 16) or (i shl 8) or i
            return
        }
        for (i in 0 until 256) {
            palette[i] = if (i < f.colorTableSize) {
                val o = f.colorTableOffset + 3 * i
                (0xFF shl 24) or (u8(o) shl 16) or (u8(o + 1) shl 8) or u8(o + 2)
            } else {
                0xFF000000.toInt()
            }
        }
    }

    private fun drawFrame(f: Frame, indices: ByteArray, count: Int, palette: IntArray, canvas: IntArray) {
        val x0 = maxOf(0, f.left)
        val x1 = minOf(width, f.left + f.width)
        if (x0 >= x1) return
        for (r in 0 until f.height) {
            val start = r * f.width
            if (start >= count) break
            val y = f.top + (if (f.interlaced) interlacedRow(r, f.height) else r)
            if (y < 0 || y >= height) continue
            val rowBase = y * width
            val end = minOf(count, start + f.width)
            for (x in x0 until x1) {
                val src = start + (x - f.left)
                if (src >= end) break
                val idx = indices[src].toInt() and 0xFF
                if (idx == f.transparentIndex) continue
                canvas[rowBase + x] = palette[idx]
            }
        }
    }

    private fun clearRect(f: Frame, canvas: IntArray) {
        val x0 = maxOf(0, f.left)
        val x1 = minOf(width, f.left + f.width)
        val y0 = maxOf(0, f.top)
        val y1 = minOf(height, f.top + f.height)
        for (y in y0 until y1) canvas.fill(0, y * width + x0, y * width + x1)
    }

    /** Maps the r-th decoded row of an interlaced image to its real row. */
    private fun interlacedRow(r: Int, h: Int): Int {
        val pass1 = (h + 7) / 8
        if (r < pass1) return r * 8
        val pass2 = (h + 3) / 8
        if (r < pass1 + pass2) return (r - pass1) * 8 + 4
        val pass3 = (h + 1) / 4
        if (r < pass1 + pass2 + pass3) return (r - pass1 - pass2) * 4 + 2
        return (r - pass1 - pass2 - pass3) * 2 + 1
    }

    private fun skipSubBlocks(start: Int): Int {
        var p = start
        while (p < data.size) {
            val n = u8(p)
            p += 1
            if (n == 0) return p
            p += n
        }
        return data.size
    }

    private fun u8(i: Int): Int = data[i].toInt() and 0xFF
    private fun u16(i: Int): Int = u8(i) or (u8(i + 1) shl 8)

    private inner class Lzw {
        private val prefix = ShortArray(4096)
        private val suffix = ByteArray(4096)
        private val stack = ByteArray(4097)

        /** Decodes up to [npix] palette indices into [out]; returns how many were produced. */
        fun decode(offset: Int, npix: Int, out: ByteArray): Int {
            if (offset >= data.size) return 0
            val minCodeSize = u8(offset)
            if (minCodeSize < 1 || minCodeSize > 11) return 0
            val clear = 1 shl minCodeSize
            val eoi = clear + 1
            for (c in 0 until clear) {
                prefix[c] = 0
                suffix[c] = c.toByte()
            }
            var codeSize = minCodeSize + 1
            var codeMask = (1 shl codeSize) - 1
            var available = clear + 2
            var oldCode = -1
            var first = 0

            var p = offset + 1
            var blockLeft = 0
            var bits = 0
            var bitCount = 0
            var outPos = 0

            while (outPos < npix) {
                while (bitCount < codeSize) {
                    if (blockLeft == 0) {
                        if (p >= data.size) return outPos
                        blockLeft = u8(p++)
                        if (blockLeft == 0) return outPos
                    }
                    if (p >= data.size) return outPos
                    bits = bits or (u8(p++) shl bitCount)
                    bitCount += 8
                    blockLeft--
                }
                var code = bits and codeMask
                bits = bits ushr codeSize
                bitCount -= codeSize

                if (code == clear) {
                    codeSize = minCodeSize + 1
                    codeMask = (1 shl codeSize) - 1
                    available = clear + 2
                    oldCode = -1
                    continue
                }
                if (code == eoi) return outPos
                if (oldCode == -1) {
                    if (code >= clear) return outPos // corrupt stream
                    out[outPos++] = suffix[code]
                    oldCode = code
                    first = code
                    continue
                }

                val inCode = code
                var top = 0
                if (code >= available) {
                    if (code > available) return outPos // corrupt stream
                    stack[top++] = first.toByte()
                    code = oldCode
                }
                while (code >= clear) {
                    if (top >= 4096) return outPos
                    stack[top++] = suffix[code]
                    code = prefix[code].toInt()
                }
                first = suffix[code].toInt() and 0xFF
                stack[top++] = first.toByte()

                if (available < 4096) {
                    prefix[available] = oldCode.toShort()
                    suffix[available] = first.toByte()
                    available++
                    if ((available and codeMask) == 0 && available < 4096) {
                        codeSize++
                        codeMask = (1 shl codeSize) - 1
                    }
                }
                oldCode = inCode
                while (top > 0 && outPos < npix) out[outPos++] = stack[--top]
            }
            return outPos
        }
    }
}

class GifFormatException(message: String) : Exception(message)
