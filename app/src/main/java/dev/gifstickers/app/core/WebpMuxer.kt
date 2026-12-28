package dev.gifstickers.app.core

import java.io.ByteArrayOutputStream

/**
 * Builds an animated WebP (RIFF / VP8X / ANIM / ANMF) out of still WebP images.
 *
 * Android can only encode still WebPs (Bitmap.compress), so each frame is encoded on its own
 * and its bitstream chunks (ALPH + VP8, or VP8L) are lifted into an ANMF chunk here.
 * Container layout follows https://developers.google.com/speed/webp/docs/riff_container
 */
object WebpMuxer {

    class Frame(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val durationMs: Int,
        /** A complete still WebP file of exactly width x height pixels. */
        val webp: ByteArray,
        /**
         * Alpha-blend this frame over the canvas. Lets unchanged pixels inside the rectangle be
         * fully transparent, which costs almost nothing to store.
         */
        val blend: Boolean = false,
    )

    fun mux(canvasWidth: Int, canvasHeight: Int, frames: List<Frame>, loopCount: Int = 0): ByteArray {
        require(frames.isNotEmpty())
        val out = ByteArrayOutputStream(frames.sumOf { it.webp.size } + 64 + frames.size * 24)
        out.write(fourCc("RIFF"))
        writeU32(out, 0) // patched below
        out.write(fourCc("WEBP"))

        out.write(fourCc("VP8X"))
        writeU32(out, 10)
        out.write(0x10 or 0x02) // alpha + animation
        writeU24(out, 0)
        writeU24(out, canvasWidth - 1)
        writeU24(out, canvasHeight - 1)

        out.write(fourCc("ANIM"))
        writeU32(out, 6)
        writeU32(out, 0) // background colour: transparent
        out.write(loopCount and 0xFF)
        out.write((loopCount shr 8) and 0xFF)

        for (f in frames) {
            require(f.x % 2 == 0 && f.y % 2 == 0) { "frame offset must be even" }
            require(f.x + f.width <= canvasWidth && f.y + f.height <= canvasHeight) { "frame outside canvas" }
            require(f.durationMs in 0..0xFFFFFF)
            val body = imageChunks(f.webp)
            out.write(fourCc("ANMF"))
            writeU32(out, 16 + body.size)
            writeU24(out, f.x / 2)
            writeU24(out, f.y / 2)
            writeU24(out, f.width - 1)
            writeU24(out, f.height - 1)
            writeU24(out, f.durationMs)
            out.write(if (f.blend) 0x00 else 0x02) // bit 1 = do not blend; disposal: none
            out.write(body)
        }

        val bytes = out.toByteArray()
        val riffSize = bytes.size - 8
        bytes[4] = riffSize.toByte()
        bytes[5] = (riffSize shr 8).toByte()
        bytes[6] = (riffSize shr 16).toByte()
        bytes[7] = (riffSize shr 24).toByte()
        return bytes
    }

    /**
     * Returns the ALPH (optional) and VP8/VP8L chunks of a still WebP, headers and padding
     * included, in file order. Metadata chunks (ICCP, EXIF, XMP) and VP8X are dropped.
     */
    fun imageChunks(webp: ByteArray): ByteArray {
        if (webp.size < 20 || !matches(webp, 0, "RIFF") || !matches(webp, 8, "WEBP")) {
            throw IllegalArgumentException("not a WebP file")
        }
        var alph: ByteArray? = null
        var pos = 12
        while (pos + 8 <= webp.size) {
            val id = String(webp, pos, 4, Charsets.US_ASCII)
            val size = u32(webp, pos + 4)
            if (size > webp.size - pos - 8) throw IllegalArgumentException("truncated WebP chunk $id")
            val s = size.toInt()
            val pad = s and 1
            val chunk = ByteArray(8 + s + pad) // padding byte stays 0
            System.arraycopy(webp, pos, chunk, 0, 8 + s)
            when (id) {
                "ALPH" -> alph = chunk
                "VP8 " -> return alph?.plus(chunk) ?: chunk
                "VP8L" -> return chunk // lossless carries its own alpha
                "ANIM", "ANMF" -> throw IllegalArgumentException("expected a still WebP")
            }
            pos += 8 + s + pad
        }
        throw IllegalArgumentException("WebP has no image data")
    }

    private fun fourCc(s: String) = s.toByteArray(Charsets.US_ASCII)

    private fun matches(b: ByteArray, at: Int, s: String): Boolean {
        for (i in s.indices) if (b[at + i] != s[i].code.toByte()) return false
        return true
    }

    private fun u32(b: ByteArray, at: Int): Long =
        (b[at].toLong() and 0xFF) or ((b[at + 1].toLong() and 0xFF) shl 8) or
            ((b[at + 2].toLong() and 0xFF) shl 16) or ((b[at + 3].toLong() and 0xFF) shl 24)

    private fun writeU24(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v shr 8) and 0xFF)
        out.write((v shr 16) and 0xFF)
    }

    private fun writeU32(out: ByteArrayOutputStream, v: Int) {
        writeU24(out, v)
        out.write((v ushr 24) and 0xFF)
    }
}
