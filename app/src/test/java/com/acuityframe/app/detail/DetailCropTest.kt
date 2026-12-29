package com.acuityframe.app.detail

import org.junit.Assert.assertEquals
import org.junit.Test

class DetailCropTest {
    @Test
    fun cropUsesOriginalPixelsAroundTheSelectedPoint() {
        val crop = detailCrop(4000, 3000, PhotoOrientation.NORMAL, PhotoPoint(0.5f, 0.5f))
        assertEquals(PixelCrop(1760, 1380, 2240, 1620), crop)
    }

    @Test
    fun portraitExifMapsTapBackToTheOriginalImage() {
        val crop = detailCrop(4000, 3000, PhotoOrientation.ROTATE_90, PhotoPoint(0.25f, 0.5f))
        assertEquals(PixelCrop(1880, 2010, 2120, 2490), crop)
    }

    @Test
    fun mirroredPhotoKeepsTheCropInsideTheImage() {
        val crop = detailCrop(4000, 3000, PhotoOrientation.FLIP_HORIZONTAL, PhotoPoint(0f, 0f))
        assertEquals(PixelCrop(3520, 0, 4000, 240), crop)
    }

    @Test
    fun smallPhotosDoNotRequestPixelsBeyondTheirBounds() {
        val crop = detailCrop(120, 150, PhotoOrientation.TRANSPOSE, PhotoPoint(0.75f, 0.25f))
        assertEquals(PixelCrop(0, 0, 120, 150), crop)
    }

    @Test
    fun everyTurnCanBeUndone() {
        val point = PhotoPoint(0.25f, 0.125f)
        for (turn in PhotoOrientation.entries) assertEquals(turn.name, point, turn.inverse.rawPoint(turn.rawPoint(point)))
    }

    @Test
    fun theDetailedPartIsFoundAgain() {
        val part = PhotoPart(0.2f, 0.3f, 0.5f, 0.9f)
        assertEquals(part, PhotoPart.read(part.note()))
        for (note in listOf(null, "", "hello", "AcuityFrame detail 1,2", "AcuityFrame detail 0,0,NaN,1", "AcuityFrame detail 0.5,0,0.2,1")) {
            assertEquals(null, PhotoPart.read(note))
        }
        // The sensor lies on its side, so its left edge is the top of an upright photo.
        val shown = part.moved(PhotoOrientation.ROTATE_90.inverse::rawPoint)
        assertEquals(listOf(0.1f, 0.2f, 0.7f, 0.5f), listOf(shown.left, shown.top, shown.right, shown.bottom).map { Math.round(it * 10) / 10f })
    }
}
