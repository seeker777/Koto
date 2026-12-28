package org.skepsun.kototoro.settings

import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dagger.hilt.android.AndroidEntryPoint
import org.skepsun.kototoro.core.prefs.AppSettings
import org.skepsun.kototoro.core.ui.BaseComposeActivity
import org.skepsun.kototoro.core.ui.theme.KototoroTheme
import org.skepsun.kototoro.reader.translate.data.OnnxModelManager
import javax.inject.Inject

/**
 * Hosts r35's translation settings: the main page, the OCR model packs, and the API page.
 * Koto's own settings cards stay where they are; this is the screen behind the Translation row.
 */
@AndroidEntryPoint
class TranslationSettingsActivity : BaseComposeActivity() {

    @Inject
    lateinit var settings: AppSettings

    @Inject
    lateinit var onnxModelManager: OnnxModelManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            KototoroTheme {
                var page by remember { mutableIntStateOf(PAGE_MAIN) }
                BackHandler(enabled = page != PAGE_MAIN) { page = PAGE_MAIN }
                when (page) {
                    PAGE_MAIN -> TranslationSettingsRoute(
                        settings = settings,
                        onnxModelManager = onnxModelManager,
                        onOpenOcrModels = { page = PAGE_OCR_MODELS },
                        onOpenApiSettings = { page = PAGE_API },
                    )

                    PAGE_OCR_MODELS -> OcrModelsRoute(
                        onnxModelManager = onnxModelManager,
                        settings = settings,
                    )

                    else -> TranslationApiSettingsRoute(
                        settings = settings,
                        onFetchModelsClick = { },
                    )
                }
            }
        }
    }

    private companion object {
        const val PAGE_MAIN = 0
        const val PAGE_OCR_MODELS = 1
        const val PAGE_API = 2
    }
}
