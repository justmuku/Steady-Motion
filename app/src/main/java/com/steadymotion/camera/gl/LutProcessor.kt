package com.steadymotion.camera.gl

import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Loads 3D LUTs (bundled assets or user-imported .cube files) and packs each
 * one into a single 2D RGBA texture using the classic "tiles" technique:
 *
 *   - N blue slices of NxN texels (N = 33)
 *   - laid out in a ceil(sqrt(N)) x ceil(sqrt(N)) tile grid
 *   - 1-texel duplicated tile edges so hardware LINEAR filtering never bleeds
 *   - sampled with manual trilinear interpolation in the fragment shader
 *
 * .cube parsing normalises DOMAIN_MIN/DOMAIN_MAX values into [0,1]
 * (adapted from PhotonCamera, github.com/bjzhou/PhotonCamera,
 * lut/CubeLutParser.kt — Apache License 2.0).
 */
class LutProcessor(private val context: Context) {

    data class Look(
        val id: String,
        val label: String,
        val assetFile: String,
        val userFile: File? = null
    )

    /** Parsed and packed LUT, ready for a GL_TEXTURE_2D upload. */
    class PackedLut(
        val look: Look,
        val rgba: ByteBuffer,
        val width: Int,
        val height: Int,
        val gridSize: Int,      // N (33)
        val tileSize: Int       // N + 2 (padded tile edges)
    )

    val looks: List<Look> = listOf(
        Look("original", "Original", ""),
        Look("vivid", "Vivid", "luts/vivid.cube"),
        Look("warm", "Golden", "luts/warm.cube"),
        Look("cool", "Arctic", "luts/cool.cube"),
        Look("mono", "Mono", "luts/mono.cube"),
        Look("noir", "Noir", "luts/noir.cube"),
        Look("vintage", "Vintage", "luts/vintage.cube"),
        Look("cinematic", "Cinematic", "luts/cinematic.cube"),
        Look("fade", "Fade", "luts/fade.cube"),
        Look("beauty", "Beauty", "luts/beauty.cube"),
        Look("cyberpunk", "Cyber", "luts/cyberpunk.cube"),
        Look("sunset", "Sunset", "luts/sunset.cube"),
        Look("cream", "Cream", "luts/cream.cube")
    )

    private val cache = HashMap<String, PackedLut>()

    /** LUTs imported by the user (persisted via [persistUserLook]). */
    @Volatile
    var userLooks: List<Look> = emptyList()
        private set

    /** Registers a user-imported .cube file so it can be packed and shown. */
    fun registerUserLook(look: Look) {
        synchronized(userLooks) {
            userLooks = (userLooks.filter { it.id != look.id } + look)
                .sortedBy { it.label.lowercase() }
        }
    }

    fun removeUserLook(id: String) {
        synchronized(userLooks) {
            userLooks = userLooks.filter { it.id != id }
        }
        cache.remove(id)
    }

    fun findLook(id: String): Look? =
        (looks + userLooks).firstOrNull { it.id == id }

    /** Parses and caches a look; safe to call from a background thread. */
    @Synchronized
    fun pack(look: Look): PackedLut {
        cache[look.id]?.let { return it }
        if (look.assetFile.isEmpty() && look.userFile == null) {
            throw IllegalArgumentException("Original has no LUT")
        }
        val parsed = parseCube(look)
        val packed = packToTexture(look, parsed)
        cache[look.id] = packed
        return packed
    }

    private data class ParsedCube(val size: Int, val values: FloatArray)

    /**
     * Minimal .cube parser: LUT_3D_SIZE followed by size^3 "r g b" lines.
     * DOMAIN_MIN/DOMAIN_MAX are honoured by normalising values into [0,1].
     */
    private fun parseCube(look: Look): ParsedCube {
        val source: Sequence<String> = if (look.userFile != null) {
            look.userFile.bufferedReader().use { r ->
                r.readLines().asSequence()
            }
        } else {
            context.assets.open(look.assetFile).bufferedReader().use { r ->
                r.readLines().asSequence()
            }
        }

        var size = 0
        var domainMin = floatArrayOf(0f, 0f, 0f)
        var domainMax = floatArrayOf(1f, 1f, 1f)
        val values = ArrayList<Float>(35937 * 3)

        source.forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach
            if (line.startsWith("TITLE") || line.startsWith("LUT_1D_SIZE") ||
                line.startsWith("LUT_3D_INPUT_SIZE")
            ) return@forEach
            if (line.startsWith("DOMAIN_MIN")) {
                parseFloatTriple(line.substringAfter("DOMAIN_MIN"))?.let { domainMin = it }
                return@forEach
            }
            if (line.startsWith("DOMAIN_MAX")) {
                parseFloatTriple(line.substringAfter("DOMAIN_MAX"))?.let { domainMax = it }
                return@forEach
            }
            if (line.startsWith("LUT_3D_SIZE")) {
                size = line.substringAfter("LUT_3D_SIZE").trim().toInt()
                return@forEach
            }
            if (size > 0) {
                val triple = parseFloatTriple(line) ?: return@forEach
                values.add(normaliseChannel(triple[0], domainMin[0], domainMax[0]))
                values.add(normaliseChannel(triple[1], domainMin[1], domainMax[1]))
                values.add(normaliseChannel(triple[2], domainMin[2], domainMax[2]))
            }
        }

        require(size > 0) { "Missing LUT_3D_SIZE" }
        require(values.size == size * size * size * 3) {
            "Wrong LUT data size: ${values.size / 3} vs ${size * size * size}"
        }
        return ParsedCube(size, values.toFloatArray())
    }

    private fun parseFloatTriple(line: String): FloatArray? {
        val parts = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.size < 3) return null
        return try {
            floatArrayOf(parts[0].toFloat(), parts[1].toFloat(), parts[2].toFloat())
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun normaliseChannel(v: Float, min: Float, max: Float): Float {
        val span = max - min
        if (span <= 1e-6f) return v.coerceIn(0f, 1f)
        return ((v - min) / span).coerceIn(0f, 1f)
    }

    /** Re-orders cube data (red fastest) into a padded, tiled 2D RGBA8888 image. */
    private fun packToTexture(look: Look, parsed: ParsedCube): PackedLut {
        val n = parsed.size
        val tile = n + 2 // 1-texel duplicated edge so LINEAR filtering never bleeds
        val tilesX = kotlin.math.ceil(kotlin.math.sqrt(n.toDouble())).toInt()
        val tilesY = tilesX
        val w = tilesX * tile
        val h = tilesY * tile
        val rgba = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())

        // .cube value at (r, g, b): idx = b*n^2 + g*n + r (r fastest), [0,1].
        fun value(r: Int, g: Int, b: Int): Triple<Float, Float, Float> {
            val cr = r.coerceIn(0, n - 1)
            val cg = g.coerceIn(0, n - 1)
            val cb = b.coerceIn(0, n - 1)
            val idx = (cb * n * n + cg * n + cr) * 3
            return Triple(parsed.values[idx], parsed.values[idx + 1], parsed.values[idx + 2])
        }

        fun putTexel(t: Triple<Float, Float, Float>) {
            rgba.put((t.first * 255f + 0.5f).toInt().toByte())
            rgba.put((t.second * 255f + 0.5f).toInt().toByte())
            rgba.put((t.third * 255f + 0.5f).toInt().toByte())
            rgba.put(255.toByte())
        }

        // Texture layout: tile t at (tx = t % tilesX, ty = t / tilesX); inside a
        // tile x = red, y = green, with a duplicated 1-texel border.
        for (ty in 0 until tilesY) {
            for (row in 0 until tile) {
                for (tx in 0 until tilesX) {
                    val b = ty * tilesX + tx
                    if (b < n) {
                        val g = row - 1 // -1 / n are the padding rows
                        for (x in 0 until tile) {
                            val r = x - 1
                            putTexel(value(r, g, b))
                        }
                    } else {
                        // Unused tile slot in the grid: fully transparent texels.
                        repeat(tile * 4) { rgba.put(0) }
                    }
                }
            }
        }
        rgba.position(0)
        return PackedLut(look, rgba, w, h, n, tile)
    }

    companion object {
        const val TILE_GRID = 6 // ceil(sqrt(33)) = 6 -> 198x198 tile grid
    }
}
