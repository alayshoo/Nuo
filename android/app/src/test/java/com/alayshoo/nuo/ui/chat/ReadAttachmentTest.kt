package com.alayshoo.nuo.ui.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReadAttachmentTest {
    @Test
    fun aSidewaysCameraPhotoGoesUprightAndWithoutItsExif() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        // A landscape frame the camera tagged "turn 90°", with a place in it.
        val file = File(context.cacheDir, "receipt.jpg")
        file.outputStream().use { Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 90, it) }
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            setAttribute(ExifInterface.TAG_GPS_LATITUDE, "38/1,42/1,0/1")
            saveAttributes()
        }
        val sent = readAttachment(context, Uri.fromFile(file))
        assertEquals("image/jpeg", sent.mediaType)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(sent.bytes, 0, sent.bytes.size, bounds)
        assertEquals(300, bounds.outWidth)
        assertEquals(400, bounds.outHeight)
        val exif = ExifInterface(sent.bytes.inputStream())
        assertNull(exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
    }
}
