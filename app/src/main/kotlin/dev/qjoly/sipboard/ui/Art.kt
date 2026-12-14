package dev.qjoly.sipboard.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.qjoly.sipboard.connectors.Connectors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** A picture plus its average colour, used to tint what surrounds it. */
class Art(val image: ImageBitmap, val tint: Color, val bytes: Int)

private val cache = object : LruCache<String, Art>(32 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Art) = value.bytes
}
private val client by lazy { Connectors.http.newBuilder().readTimeout(15, TimeUnit.SECONDS).build() }

/** Loads [url] once, decoded to about [maxSize] px; the previous picture stays shown until the new one is ready. */
@Composable
fun rememberArt(url: String?, maxSize: Int = 256): Art? {
    val key = url?.let { "$maxSize $it" }
    val art by produceState(key?.let { cache.get(it) }, key) {
        if (url == null || key == null) {
            value = null
            return@produceState
        }
        value = cache.get(key) ?: withContext(Dispatchers.IO) { runCatching { load(url, maxSize) }.getOrNull() }?.also { cache.put(key, it) }
    }
    return art
}

private fun load(url: String, maxSize: Int): Art? {
    val bytes = client.newCall(Request.Builder().url(url).build()).execute().use { if (it.isSuccessful) it.body.bytes() else null }
        ?: return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSize) sample *= 2
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        ?: return null
    val average = Bitmap.createScaledBitmap(bitmap, 1, 1, true).getPixel(0, 0)
    return Art(bitmap.asImageBitmap(), Color(average), bitmap.byteCount)
}
