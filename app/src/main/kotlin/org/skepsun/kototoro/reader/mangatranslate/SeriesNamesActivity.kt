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
                        if (entries.isEmpty()) {
                            SettingsInfoPreference(
                                title = "لسه مفيش أسماء",
                                summary = "أول صفحة جديدة تترجمها بالـAI في السلسلة دي بتجيب الأسماء لوحدها.",
                            )
                        } else {
                            SettingsInfoPreference(
                                title = "أسماء محفوظة: ${entries.size}",
                                summary = "بتتدخل في ترجمة الـAI تلقائيًا. الاسم اللي تكتبه بإيدك مش بيتغيرش.",
                            )
                        }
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
                            title = "إعادة الاستخراج",
                            summary = "يمسح الأسماء التلقائية ويسيب اللي كتبتها، ويستخرج من أول صفحة جديدة",
                            iconRes = R.drawable.ic_auto_fix,
                        ) {
                            TranslateSession.forgetLearned(activity, mangaId, language)
                            TranslateSession.clearExtractionAttempt(activity, mangaId, language)
                            reload()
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
