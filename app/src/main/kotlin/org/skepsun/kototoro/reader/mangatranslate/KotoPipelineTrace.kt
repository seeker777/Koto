package org.skepsun.kototoro.reader.mangatranslate

/**
 * r94: one line per stage of the ported page path, in the log the user can copy.
 *
 * The process was killed while translating a page and left nothing behind to say where. Every
 * stage now records the page, what it was holding and how much heap the app had at that moment,
 * so the next kill names its own cause instead of leaving us to guess.
 */
internal object KotoPipelineTrace {

    fun stage(pageId: Long, stage: String, detail: String = "") {
        val runtime = Runtime.getRuntime()
        val usedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L)
        val maxMb = runtime.maxMemory() / (1024L * 1024L)
        TranslateStore.record(
            "pipe page=$pageId $stage mem=${usedMb}/${maxMb}MB" +
                if (detail.isBlank()) "" else " $detail",
        )
    }
}
