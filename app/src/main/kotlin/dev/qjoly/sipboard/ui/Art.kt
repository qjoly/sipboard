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
class Art(val image: ImageBitmap, val tint: Color)

private val cache = LruCache<String, Art>(8)
private val client by lazy { Connectors.http.newBuilder().readTimeout(15, TimeUnit.SECONDS).build() }

/** Loads [url] once; the previous picture stays shown until the new one is ready. */
@Composable
fun rememberArt(url: String?): Art? {
    val art by produceState(url?.let { cache.get(it) }, url) {
        if (url == null) {
            value = null
            return@produceState
        }
        value = cache.get(url) ?: withContext(Dispatchers.IO) { runCatching { load(url) }.getOrNull() }?.also { cache.put(url, it) }
    }
    return art
}

private fun load(url: String): Art? {
    val bytes = client.newCall(Request.Builder().url(url).build()).execute().use { if (it.isSuccessful) it.body.bytes() else null }
        ?: return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 256) sample *= 2
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        ?: return null
    val average = Bitmap.createScaledBitmap(bitmap, 1, 1, true).getPixel(0, 0)
    return Art(bitmap.asImageBitmap(), Color(average))
}
