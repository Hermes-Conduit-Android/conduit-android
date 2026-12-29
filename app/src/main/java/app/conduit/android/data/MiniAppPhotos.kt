package app.conduit.android.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import androidx.core.graphics.createBitmap
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.math.max
import kotlin.math.roundToInt

/** Why a question's photos can't be sent; [message] is shown to the user. */
class MiniAppPhotoException(message: String) : Exception(message)

/**
 * The photos of a `hermes.ask(prompt, { images: [file] })`. [SCRIPT] makes them
 * smaller in the page, so little has to cross to Conduit. [prepare] then trusts
 * nothing about them: each is decoded here and written out as a new JPEG, which
 * also leaves its location and other metadata behind.
 */
object MiniAppPhotos {
    const val MAX_PHOTOS = 5
    const val MAX_PHOTO_BYTES = 4 * 1024 * 1024
    private const val MAX_PHOTO_BASE64 = (MAX_PHOTO_BYTES + 2) / 3 * 4

    /** All of a question's photos together: they are held in memory at once. */
    private const val MAX_TOTAL_BASE64 = 3 * MAX_PHOTO_BASE64

    /** The largest request with photos: [MAX_TOTAL_BASE64], and room for the text. */
    const val MAX_REQUEST = MAX_TOTAL_BASE64 + 256 * 1024

    /** More than any phone's camera; a crafted picture this large could use up the memory. */
    private const val MAX_PIXELS = 200_000_000L

    private const val PIXEL_SIZE = PictureUpload.UNTOUCHED_PIXEL_SIZE

    /**
     * `photos(options)` for both `hermes` shims: a promise of `options.images`
     * as base64, made smaller one at a time to spare memory. A format the page
     * can't draw (HEIC) goes as it is, for [prepare] to try.
     */
    const val SCRIPT = """
        function small(f){return createImageBitmap(f).then(function(b){
        var s=Math.min(1,$PIXEL_SIZE/Math.max(b.width,b.height)),c=document.createElement('canvas'),x=c.getContext('2d');
        c.width=Math.max(1,Math.round(b.width*s));c.height=Math.max(1,Math.round(b.height*s));
        x.fillStyle='#fff';x.fillRect(0,0,c.width,c.height);x.drawImage(b,0,0,c.width,c.height);b.close();
        return new Promise(function(done){c.toBlob(done,'image/jpeg',0.85);});}).catch(function(){}).then(function(b){return b||f;});}
        function photo(f){if(!(f instanceof Blob))return Promise.reject(new TypeError('Each image must be a File or a Blob'));
        return small(f).then(function(b){return new Promise(function(res,rej){
        if(b.size>$MAX_PHOTO_BYTES){rej(new Error('That photo is too large'));return;}
        var r=new FileReader();r.onload=function(){res(r.result.split(',')[1]||'');};r.onerror=function(){rej(new Error('That photo can\'t be read'));};r.readAsDataURL(b);});});}
        function photos(o){var i=o&&o.images,l=i==null?[]:i.length>=0?Array.from(i):[i];
        if(l.length>$MAX_PHOTOS)return Promise.reject(new Error('A question can have up to $MAX_PHOTOS photos'));
        var n=0;return l.reduce(function(p,f){return p.then(function(a){return photo(f).then(function(d){
        if((n+=d.length)>$MAX_TOTAL_BASE64)throw new Error('Those photos are too large together');a.push(d);return a;});});},Promise.resolve([]));}
    """

    /** The JPEGs to send for a page's base64 [images], or [MiniAppPhotoException] if any of them can't go. */
    fun prepare(images: List<String>): List<ByteArray> {
        if (images.size > MAX_PHOTOS) throw MiniAppPhotoException(trf("A question can have up to %s photos", MAX_PHOTOS))
        if (images.any { it.length > MAX_PHOTO_BASE64 }) throw MiniAppPhotoException(tr("That photo is too large"))
        if (images.sumOf { it.length } > MAX_TOTAL_BASE64) throw MiniAppPhotoException(tr("Those photos are too large together"))
        return images.map { jpeg(it) ?: throw MiniAppPhotoException(tr("That photo can't be read")) }
    }

    private fun jpeg(base64: String): ByteArray? = try {
        val bytes = Base64.getDecoder().decode(base64)
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) {
            null
        } else if (options.outWidth.toLong() * options.outHeight > MAX_PIXELS) {
            throw MiniAppPhotoException(tr("That photo is too large"))
        } else {
            options.inJustDecodeBounds = false
            options.inSampleSize = PictureUpload.sampleSize(options.outWidth, options.outHeight, PIXEL_SIZE)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.let { encode(it, upright(bytes)) }
        }
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }

    /** The turn that puts the photo upright: a camera notes it in the file, and decoding leaves it out. */
    private fun upright(bytes: ByteArray): Matrix {
        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        return Matrix().apply {
            when (orientation) {
                3, 4 -> setRotate(180f)
                5, 6 -> setRotate(90f)
                7, 8 -> setRotate(270f)
            }
            if (orientation in listOf(2, 4, 5, 7)) postScale(-1f, 1f)
        }
    }

    private fun encode(photo: Bitmap, upright: Matrix): ByteArray {
        val scale = minOf(1f, PIXEL_SIZE.toFloat() / max(photo.width, photo.height))
        val out = createBitmap(max(1, (photo.width * scale).roundToInt()), max(1, (photo.height * scale).roundToInt()))
        Canvas(out).apply {
            drawColor(Color.WHITE) // JPEG has no see-through pixels.
            drawBitmap(photo, null, Rect(0, 0, out.width, out.height), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        photo.recycle()
        val turned = Bitmap.createBitmap(out, 0, 0, out.width, out.height, upright, true)
        return ByteArrayOutputStream().use {
            turned.compress(Bitmap.CompressFormat.JPEG, PictureUpload.JPEG_QUALITY, it)
            turned.recycle()
            out.recycle()
            it.toByteArray()
        }
    }
}
