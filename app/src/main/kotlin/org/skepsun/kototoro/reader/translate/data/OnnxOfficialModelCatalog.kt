package org.skepsun.kototoro.reader.translate.data

data class OnnxOfficialModel(
    val id: String,
    val title: String,
    val version: String,
    val category: OnnxModelCategory = OnnxModelCategory.CLASSIC_TRANSLATION,
    val archiveUrl: String? = null,
    val sha256: String? = null,
    val files: List<OnnxModelFile> = emptyList(),
    val description: String,
)

enum class OnnxModelCategory {
    CLASSIC_TRANSLATION,
    BUBBLE_DETECTION,
    OCR_DETECTOR,
    OCR_RECOGNIZER,
    IMAGE_SUPER_RESOLUTION,
}

data class OnnxModelFile(
    val fileName: String,
    val downloadUrl: String,
    val sha256: String? = null,
)

/**
 * r93: one detector, the one this build ships inside the APK. The catalog the pipeline came
 * with offered a dozen downloadable OCR and translation models; this build carries neither
 * their downloader nor their model screens, so the list is the detector and nothing else.
 */
object OnnxOfficialModelCatalog {

    const val DETECTOR_ID = "comic_text_and_bubble_detector_detr"

    val models: List<OnnxOfficialModel> = listOf(
        OnnxOfficialModel(
            id = DETECTOR_ID,
            title = "Comic Text & Bubble Detector (RT-DETR)",
            version = "v4s-int8",
            category = OnnxModelCategory.BUBBLE_DETECTION,
            files = listOf(
                OnnxModelFile(
                    fileName = "detector.onnx",
                    downloadUrl = "bundled",
                ),
            ),
            description = "RT-DETR-v2 fine-tuned on manga and comics, bundled with the app.",
        ),
    )

    fun findById(id: String): OnnxOfficialModel? = models.firstOrNull { it.id == id }
}
