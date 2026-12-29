package com.acuityframe.app.burst

import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoDetailTest {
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
