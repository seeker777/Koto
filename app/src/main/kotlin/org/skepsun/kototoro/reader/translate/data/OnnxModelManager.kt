package org.skepsun.kototoro.reader.translate.data

import android.content.Context
import org.skepsun.kototoro.core.LocalizedAppContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * r93: stands in for the pipeline's model downloader. The one model the page path uses is
 * already inside the APK, so this hands the detector engine a directory holding it instead
 * of fetching anything. Nothing here reaches the network.
 */
@Singleton
class OnnxModelManager @Inject constructor(
    @LocalizedAppContext private val context: Context,
) {

    fun getModelDir(modelId: String): File {
        val dir = File(context.filesDir, "onnx/$modelId")
        val target = File(dir, DETECTOR_FILE)
        if (!target.isFile || target.length() != BUNDLED_SIZE) {
            runCatching {
                dir.mkdirs()
                context.assets.open(BUNDLED_ASSET).use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            }
        }
        return dir
    }

    fun isModelDownloaded(modelId: String): Boolean = modelId == OnnxOfficialModelCatalog.DETECTOR_ID

    suspend fun ensureModelReady(
        model: OnnxOfficialModel,
        onProgress: ((DownloadProgress) -> Unit)? = null,
    ): String = getModelDir(model.id).absolutePath

    data class DownloadProgress(
        val modelId: String,
        val downloadedBytes: Long,
        val totalBytes: Long,
    )

    private companion object {
        const val BUNDLED_ASSET = "bubble/comic_text_bubble_rtdetr_v4s_int8.onnx"
        const val DETECTOR_FILE = "detector.onnx"
        const val BUNDLED_SIZE = 11_120_765L
    }
}
