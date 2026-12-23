package dev.hiorcraft.mapmerge.core.region

/**
 * Fuehrt mehrere Staende derselben Region zusammen: Die neueste gewinnt, fehlende Kacheln
 * (16x16-Bloecke) werden aus den aelteren Staenden gefuellt.
 */
object RegionMerger {
    /** Ab diesem Anteil abweichender Pixel in gemeinsamen Kacheln gilt eine Region als verdaechtig. */
    const val MISMATCH_THRESHOLD = 0.5

    /** Weniger gemeinsame Kacheln sind zu wenig fuer eine Aussage. */
    const val MIN_OVERLAP_TILES = 2

    private const val HEIGHT_BITS = (0xFF shl 12) or (0xF shl 25)

    class Result(
        val data: RegionData,
        /** Kacheln, die aus aelteren Staenden ergaenzt wurden. */
        val filledTiles: Int,
        /** Kacheln, die sowohl im neuesten als auch in einem aelteren Stand vorkommen. */
        val overlappingTiles: Int,
        /** Mittlerer Anteil abweichender Pixel in den gemeinsamen Kacheln (0..1). */
        val mismatchRatio: Double,
    ) {
        val looksLikeDifferentWorlds: Boolean
            get() = overlappingTiles >= MIN_OVERLAP_TILES && mismatchRatio > MISMATCH_THRESHOLD
    }

    /** @param newestFirst Staende derselben Region, der neueste zuerst. */
    fun merge(newestFirst: List<RegionData>): Result {
        require(newestFirst.isNotEmpty())
        val newest = newestFirst[0]
        val merged = newest.tiles.copyOf()
        var filled = 0
        var overlapping = 0
        var mismatchSum = 0.0

        for (index in merged.indices) {
            val top = newest.tiles[index]
            if (top != null) {
                // Vergleich nur gegen den naechstaelteren Stand, der die Kachel ebenfalls kennt.
                val other = newestFirst.asSequence().drop(1).mapNotNull { it.tiles[index] }.firstOrNull()
                if (other != null) {
                    overlapping++
                    mismatchSum += mismatch(top, other)
                }
            } else {
                val fill = newestFirst.asSequence().drop(1).mapNotNull { it.tiles[index] }.firstOrNull()
                if (fill != null) {
                    merged[index] = fill
                    filled++
                }
            }
        }
        val ratio = if (overlapping == 0) 0.0 else mismatchSum / overlapping
        return Result(RegionData(merged), filled, overlapping, ratio)
    }

    /**
     * Anteil der Pixel, die nach unterschiedlichem Gelaende aussehen. Biome aendern sich durch Bauen
     * nicht; Block UND Hoehe gleichzeitig aendern sich nur an umgebauten Stellen. Licht, Overlays
     * und Ähnliches werden bewusst ignoriert.
     */
    internal fun mismatch(a: Tile, b: Tile): Double {
        var different = 0
        for (i in a.pixels.indices) {
            val pa = a.pixels[i]
            val pb = b.pixels[i]
            val biomeDiffers = pa.biome != null && pb.biome != null && pa.biome != pb.biome
            val heightDiffers =
                (pa.params and HEIGHT_BITS) != (pb.params and HEIGHT_BITS) || pa.heightByte != pb.heightByte
            if (biomeDiffers || (heightDiffers && pa.state != pb.state)) different++
        }
        return different.toDouble() / a.pixels.size
    }
}
