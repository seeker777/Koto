package org.skepsun.kototoro.reader.mangatranslate

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * r89: where a bubble begins and ends, read from the page image instead of guessed
 * from the lettering's spacing.
 *
 * The model is a quantised RT-DETR-v2 (Apache-2.0, `ogkalu/comic-text-and-bubble-detector`,
 * file `detector-v4-s_int8.onnx`, 11.1 MB in the assets). It answers three classes:
 * 0 a speech bubble's outline, 1 the text inside one, 2 text outside every bubble.
 * Only class 0 is used here: those boxes are the boundary the grouping has never had.
 *
 * Every failure - no model, no runtime, an image it cannot read - returns an empty
 * list, and an empty list means the page is grouped exactly as it was before this
 * class existed. Nothing downstream has to know detection was ever attempted.
 */
class BubbleDetector(private val context: Context) {

    /**
     * One area the detector found: a bubble's outline, or a run of lettering. Both are
     * regions the grouping can use - a balloon and a rectangular caption label are the
     * same thing to a page: an area whose text belongs together and nobody else's does.
     */
    class Region(val box: BubbleGrouping.Box, val isBubble: Boolean)

    /** Regions in page-normalised coordinates, 0..1 on each axis. */
    fun regions(bitmap: Bitmap): List<Region> {
        if (unavailable) return emptyList()
        return try {
            val active = session ?: synchronized(this) { session ?: open() } ?: return emptyList()
            detect(active, bitmap)
        } catch (e: Throwable) {
            // One failure is enough: the page falls back to the geometry rule and the
            // trail says why, rather than paying for a failing session on every page.
            unavailable = true
            TranslateStore.record("bubble detection off: ${e.message ?: e::class.java.simpleName}")
            emptyList()
        }
    }

    private fun open(): OrtSession? {
        val bytes = try {
            context.assets.open(MODEL_ASSET).use { it.readBytes() }
        } catch (e: Exception) {
            TranslateStore.record("bubble model missing: ${e.message}")
            unavailable = true
            return null
        }
        val options = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(2)
        }
        return try {
            val created = OrtEnvironment.getEnvironment().createSession(bytes, options)
            TranslateStore.record("bubble model loaded")
            created
        } catch (e: Throwable) {
            TranslateStore.record("bubble model failed to load: ${e.message}")
            unavailable = true
            null
        }
    }

    private fun detect(session: OrtSession, bitmap: Bitmap): List<Region> {
        val input = bitmap.toInputTensor()
        val sizes = OnnxTensor.createTensor(
            OrtEnvironment.getEnvironment(),
            LongBuffer.wrap(longArrayOf(bitmap.width.toLong(), bitmap.height.toLong())),
            longArrayOf(1, 2),
        )
        try {
            session.run(mapOf(INPUT_NAME to input, SIZES_NAME to sizes)).use { out ->
                val labels = (out.get(LABELS).get() as OnnxTensor).longBuffer
                val scores = (out.get(SCORES).get() as OnnxTensor).floatBuffer
                val boxes = (out.get(BOXES).get() as OnnxTensor).floatBuffer
                val found = ArrayList<Region>()
                val width = bitmap.width.toFloat()
                val height = bitmap.height.toFloat()
                val pageArea = width * height
                for (query in 0 until QUERIES) {
                    if (scores.get(query) < SCORE_THRESHOLD) continue
                    val cls = labels.get(query).toInt()
                    // r92: bubble, text inside a bubble, text outside one. All three are
                    // regions; the engine folds a text region that sits in a bubble into
                    // that bubble, so a balloon stays one area and a caption is its own.
                    if (cls != BUBBLE_CLASS && cls != TEXT_IN_BUBBLE && cls != TEXT_FREE) continue
                    // The export answers x1,y1,x2,y2 in the original page's pixels.
                    val x1 = boxes.get(query * 4).coerceIn(0f, width)
                    val y1 = boxes.get(query * 4 + 1).coerceIn(0f, height)
                    val x2 = boxes.get(query * 4 + 2).coerceIn(0f, width)
                    val y2 = boxes.get(query * 4 + 3).coerceIn(0f, height)
                    if (x2 - x1 < MIN_SIDE || y2 - y1 < MIN_SIDE) continue
                    // A box over most of the page is a panel read as a bubble: using it
                    // would join every bubble on the page into one.
                    if ((x2 - x1) * (y2 - y1) > pageArea * MAX_PAGE_SHARE) continue
                    found.add(
                        Region(
                            BubbleGrouping.Box(x1 / width, y1 / height, x2 / width, y2 / height, 0f, 0f),
                            isBubble = cls == BUBBLE_CLASS,
                        ),
                    )
                }
                TranslateStore.record(
                    "regions detected=${found.size} bubbles=${found.count { it.isBubble }} " +
                        "page=${bitmap.width}x${bitmap.height}",
                )
                return found
            }
        } finally {
            input.close()
            sizes.close()
        }
    }

    /** The 640x640 RGB the model was trained on: stretched, scaled to 0..1, no mean or std. */
    private fun Bitmap.toInputTensor(): OnnxTensor {
        val scaled = Bitmap.createScaledBitmap(this, INPUT_SIDE, INPUT_SIDE, true)
        val pixels = IntArray(INPUT_SIDE * INPUT_SIDE)
        scaled.getPixels(pixels, 0, INPUT_SIDE, 0, 0, INPUT_SIDE, INPUT_SIDE)
        if (scaled !== this) scaled.recycle()
        val plane = INPUT_SIDE * INPUT_SIDE
        val data = FloatArray(3 * plane)
        for (index in pixels.indices) {
            val rgb = pixels[index]
            data[index] = ((rgb shr 16) and 0xFF) / 255f
            data[plane + index] = ((rgb shr 8) and 0xFF) / 255f
            data[2 * plane + index] = (rgb and 0xFF) / 255f
        }
        return OnnxTensor.createTensor(
            OrtEnvironment.getEnvironment(),
            FloatBuffer.wrap(data),
            longArrayOf(1, 3, INPUT_SIDE.toLong(), INPUT_SIDE.toLong()),
        )
    }

    @Volatile
    private var session: OrtSession? = null

    @Volatile
    private var unavailable = false

    private companion object {
        const val MODEL_ASSET = "bubble/comic_text_bubble_rtdetr_v4s_int8.onnx"
        const val INPUT_NAME = "images"
        const val SIZES_NAME = "orig_target_sizes"
        const val LABELS = "labels"
        const val SCORES = "scores"
        const val BOXES = "boxes"
        const val INPUT_SIDE = 640
        const val QUERIES = 300
        const val BUBBLE_CLASS = 0
        const val TEXT_IN_BUBBLE = 1
        const val TEXT_FREE = 2
        const val SCORE_THRESHOLD = 0.5f
        const val MIN_SIDE = 8f
        const val MAX_PAGE_SHARE = 0.6f
    }
}
