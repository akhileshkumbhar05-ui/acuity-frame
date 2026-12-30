package com.acuityframe.app.burst

import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoDetailTest {
    @Test
    fun onlyPlainPartsAreLeftOut() {
        val random = java.util.Random(1)
        fun gray(value: Int) = 0xff000000.toInt() or value * 0x10101
        // A shaded wall with a little noise, and the same with one faint line.
        val wall = IntArray(60 * 40) { gray(100 + it % 60 / 4 + random.nextInt(3)) }
        assertTrue(isPlain(wall, 60))
        assertTrue(!isPlain(wall.copyOf().also { for (y in 10 until 30) it[y * 60 + 30] = gray(90) }, 60))
        // Red on green of the same brightness stands out too.
        assertTrue(!isPlain(IntArray(60 * 40) { if (it % 60 < 30) 0xffa01000.toInt() else 0xff10a000.toInt() }, 60))
    }

    @Test
    fun tilesCoverEveryPixelOnceWithItsNeighbors() {
        for ((width, height) in listOf(50 to 90, 224 to 224, 225 to 611)) {
            val covered = IntArray(width * height)
            forEachTile(width, height, 224, 10) { tile ->
                assertTrue(tile.left + tile.width <= width && tile.top + tile.height <= height)
                assertTrue(tile.keepColumns.first - tile.left >= minOf(10, tile.keepColumns.first))
                assertTrue(tile.left + tile.width - 1 - tile.keepColumns.last >= minOf(10, width - 1 - tile.keepColumns.last))
                for (y in tile.keepRows) for (x in tile.keepColumns) covered[y * width + x]++
            }
            assertTrue("$width x $height", covered.all { it == 1 })
        }
    }
}
