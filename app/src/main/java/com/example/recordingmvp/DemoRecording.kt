package com.example.recordingmvp

// Google FLEURS, cmn_hans_cn dev (CC BY 4.0). Edited transcript with SenseVoice onsets.
internal val demoRecording = RecordingEntity(-2L, "自然漫游 · 岛屿、河流与草原", "nature.wav", "",
    "audio/wav", 29320, 938284, 0, 0, "Saved", "Google FLEURS")

internal val demoSegments by lazy {
    fun line(id: Long, start: Long, end: Long, text: String, vararg ticks: Int): TranscriptSegmentEntity {
        val words = alignWords(text, text.map { it.toString() }.toTypedArray(),
            FloatArray(ticks.size) { ticks[it] * .06f }, start, end)
        return TranscriptSegmentEntity(id, 0, id.toInt() - 1, start, end, text, 0, words.encodeTimes())
    }
    listOf(
        line(1, 579, 6814, "因为远离大陆，哺乳动物无法长途跋涉而来，使得巨龟成为科隆群岛主要的食草动物。",
            2,4,7,9,13,15,17,19,22,24,26,28,30,33,35,38,40,44,45,47,48,50,54,57,60,62,64,67,70,72,78,86,88,91,94,97,99,101),
        line(2, 9336, 14143, "亚马逊河也是地球上最宽的河流，有些河段的宽度可达6英里。",
            2,4,7,10,13,15,18,20,22,26,29,32,35,37,40,45,48,51,53,56,59,61,65,68,71,75,77,79),
        line(3, 16590, 26581, "游猎活动也许是非洲最吸引人的旅游活动，也是许多游客行程中的亮点。",
            34,36,41,43,47,49,53,57,61,65,75,79,82,85,93,96,101,104,108,117,122,126,128,132,134,141,144,147,150,156,159,166)
    )
}
