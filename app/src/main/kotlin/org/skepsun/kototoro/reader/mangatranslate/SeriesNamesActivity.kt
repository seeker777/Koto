package org.skepsun.kototoro.reader.mangatranslate

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.skepsun.kototoro.R
import org.skepsun.kototoro.core.ui.theme.KototoroTheme
import org.skepsun.kototoro.settings.compose.SettingsActionPreference
import org.skepsun.kototoro.settings.compose.SettingsInfoPreference
import org.skepsun.kototoro.settings.compose.SettingsPreferenceGroup
import org.skepsun.kototoro.settings.compose.SettingsSectionScaffold

/**
 * r84: the series name list, per title, editable. Everything the translator
 * learns arrives here automatically; a name he types is marked as his and is
 * never overwritten by a later extraction or a later page.
 */
class SeriesNamesActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TranslateSettings.init(this)
        setContent {
            KototoroTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    SettingsSectionScaffold(
                        title = "أسماء الشخصيات",
                        onNavigateUp = { finish() },
                    ) {
                        NamesScreen(this@SeriesNamesActivity)
                    }
                }
            }
        }
    }
}

private data class NameDraft(val name: String, val arabic: String)

@Composable
private fun NamesScreen(activity: ComponentActivity) {
    val mangaId = TranslateSettings.currentMangaId(activity)
    val language = TranslateSettings.sourceLanguage(activity)
    var entries by remember {
        mutableStateOf(TranslateSession.rememberedNames(activity, mangaId, language))
    }
    var draft by remember { mutableStateOf<NameDraft?>(null) }
    var deleting by remember { mutableStateOf<RememberedName?>(null) }
    var extracting by remember { mutableStateOf(false) }

    fun reload() {
        entries = TranslateSession.rememberedNames(activity, mangaId, language)
    }

    LazyColumn(modifier = Modifier.fillMaxWidth()) {
        item {
            SettingsPreferenceGroup(title = "السلسلة الحالية") {
                if (mangaId == 0L) {
                    item {
                        SettingsInfoPreference(
                            title = "مفيش سلسلة مفتوحة",
                            summary = "افتح مانهوا الأول، وبعدها الأسماء بتتسجل على السلسلة دي لوحدها.",
                        )
                    }
                } else {
                    item {
                        SettingsInfoPreference(
                            title = "أسماء محفوظة: ${entries.size}",
                            summary = "بتتدخل في ترجمة الـAI تلقائيًا. الاسم اللي تكتبه بإيدك مش بيتغيرش.",
                        )
                    }
                    item {
                        SettingsActionPreference(
                            title = "إضافة اسم",
                            summary = "الاسم بالكوري، والكتابة بالعربي اللي عايزها في كل صفحة",
                            iconRes = R.drawable.ic_auto_fix,
                        ) { draft = NameDraft("", "") }
                    }
                    for (entry in entries) {
                        item {
                            SettingsActionPreference(
                                title = entry.name,
                                summary = entry.arabic + if (entry.locked) " • يدوي" else " • تلقائي",
                                iconRes = R.drawable.ic_auto_fix,
                            ) {
                                draft = NameDraft(entry.name, entry.arabic)
                            }
                        }
                    }
                    item {
                        SettingsActionPreference(
                            title = if (extracting) "بيستخرج..." else "إعادة الاستخراج",
                            summary = "يمسح الأسماء التلقائية ويسيب اللي كتبتها، ويستخرج تاني من الصفحات اللي قريتها",
                            iconRes = R.drawable.ic_auto_fix,
                        ) {
                            if (!extracting) {
                                extracting = true
                                TranslateSession.forgetLearned(activity, mangaId, language)
                                TranslateSession.clearExtractionAttempt(activity, mangaId, language)
                                reload()
                                activity.lifecycleScope.launch {
                                    val message = extractNamesNow(activity, mangaId, language)
                                    extracting = false
                                    reload()
                                    android.widget.Toast.makeText(
                                        activity,
                                        message,
                                        android.widget.Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val current = draft
    if (current != null) {
        AlertDialog(
            onDismissRequest = { draft = null },
            title = { Text(if (current.name.isBlank()) "إضافة اسم" else current.name) },
            text = {
                androidx.compose.foundation.layout.Column {
                    OutlinedTextField(
                        value = current.name,
                        onValueChange = { draft = current.copy(name = it) },
                        label = { Text("بالكوري") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    )
                    OutlinedTextField(
                        value = current.arabic,
                        onValueChange = { draft = current.copy(arabic = it) },
                        label = { Text("بالعربي") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        TranslateSession.rememberName(
                            activity, mangaId, language, current.name, current.arabic, locked = true,
                        )
                        draft = null
                        reload()
                    },
                ) { Text("حفظ") }
            },
            dismissButton = {
                TextButton(onClick = {
                    if (current.name.isNotBlank() && current.arabic.isNotBlank()) {
                        deleting = RememberedName(current.name, current.arabic, true)
                    }
                    draft = null
                }) { Text("حذف") }
            },
        )
    }

    val doomed = deleting
    if (doomed != null) {
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("حذف ${doomed.name}؟") },
            text = { Text("هيتشال من قاموس السلسلة، والترجمة الجاية هتستخدم اسم تاني.") },
            confirmButton = {
                TextButton(onClick = {
                    TranslateSession.forgetName(activity, mangaId, language, doomed.name)
                    deleting = null
                    reload()
                }) { Text("حذف") }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text("إلغاء") }
            },
        )
    }
}

/**
 * r86: the button builds the list now, from what this series already translated,
 * instead of telling him to go and translate a new page. The pages he read carry
 * the cast, and they are already on disk: the stored sample first, then the pages
 * of the open reader, under whichever engine stored them.
 */
private suspend fun extractNamesNow(
    activity: ComponentActivity,
    mangaId: Long,
    language: String,
): String {
    if (mangaId == 0L) return "مفيش سلسلة مفتوحة"
    val config = TranslateSession.aiConfig(activity) ?: return "محتاج مفتاح AI والمحرك على AI"
    val cache = TranslateCache(activity)
    val engines = listOf(TranslateSession.aiTag(config), "fast")
    val texts = ArrayList<String>()
    texts.addAll(TranslateSession.nameSample(activity, mangaId, language))
    if (texts.size < 20) {
        for (page in ReaderPageListHolder.pages) {
            val blocks = engines.firstNotNullOfOrNull { engine ->
                listOf(false, true).firstNotNullOfOrNull { overlay ->
                    cache.read(cache.key(page.id, overlay, engine))?.first
                }
            } ?: continue
            texts.addAll(blocks.map { it.original })
            if (texts.size >= 60) break
        }
    }
    val sample = texts.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(60)
    if (sample.isEmpty()) return "لسه مفيش نص متخزن للسلسلة دي — افتح صفحة فيها الأول"
    val names = NameExtraction.extract(TranslateSession.AI, config, sample)
    if (names.isEmpty()) return "مفيش أسماء طلعت من الصفحات دي"
    for ((name, arabic) in names) {
        TranslateSession.rememberName(activity, mangaId, language, name, arabic, locked = false)
    }
    TranslateStore.record("names extraction manual series=$mangaId names=${names.size}")
    return "اتضاف ${names.size} اسم"
}
