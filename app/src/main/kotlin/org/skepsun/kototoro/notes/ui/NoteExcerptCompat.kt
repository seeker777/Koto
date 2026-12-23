package org.skepsun.kototoro.notes.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** What the note excerpt sheet shows: the quoted text or the cropped page, plus the note. */
internal data class NoteExcerptData(
    val selectedText: String,
    val bookTitle: String,
    val chapterTitle: String,
    val author: String,
    val note: String?,
    val imageUri: String? = null,
)

internal class NoteMarkingPalette(val lineColor: Color)

private val NOTE_MARKING_COLORS = listOf(
    Color(0xFFF9A825),
    Color(0xFF7CB342),
    Color(0xFF039BE5),
    Color(0xFFD81B60),
    Color(0xFF8E24AA),
    Color(0xFF6D4C41),
)

internal fun noteMarkingColor(id: Int?): NoteMarkingPalette {
    val size = NOTE_MARKING_COLORS.size
    return NoteMarkingPalette(NOTE_MARKING_COLORS[Math.floorMod(id ?: 0, size)])
}

internal fun formatNoteTimestamp(positionMs: Long): String {
    val totalSeconds = positionMs / 1000L
    return "%d:%02d".format(totalSeconds / 60L, totalSeconds % 60L)
}

@Composable
internal fun NoteExcerptSheet(data: NoteExcerptData, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(androidx.compose.ui.res.stringResource(android.R.string.ok))
            }
        },
        title = {
            Text(
                text = data.bookTitle.ifBlank { data.chapterTitle },
                style = MaterialTheme.typography.titleMedium,
            )
        },
        text = {
            Column {
                if (data.chapterTitle.isNotBlank()) {
                    Text(text = data.chapterTitle, style = MaterialTheme.typography.labelMedium)
                    Spacer(modifier = Modifier.height(8.dp))
                }
                if (data.selectedText.isNotBlank()) {
                    Text(text = data.selectedText, style = MaterialTheme.typography.bodyMedium)
                }
                val note = data.note
                if (!note.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(text = note, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
    )
}
