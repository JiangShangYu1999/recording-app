package com.example.recordingmvp

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File
import kotlin.math.roundToLong
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeetingAccuracy {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val app = runner.targetContext
    private val dir = File(app.filesDir, "models/speakers-v1")
    @get:Rule val files = TemporaryFolder(app.cacheDir)
    private fun report(line: String) { Log.i("MeetingAccuracy", line) }

    // 10 ms frames, zero collar. Include simultaneous speech, silence and unmatched labels.
    private fun score(ref: List<SpeakerTurn>, actual: List<SpeakerTurn>): String {
        val permutations = listOf("0123","0132","0213","0231","0312","0321")
        val cost = IntArray(permutations.size)
        var total = 0
        fun List<SpeakerTurn>.speaking(t: Long) = filter { it.speaker > 0 && t >= it.startMs && t < it.endMs }
            .map { it.speaker }.toSet()
        for (t in 5L until 90000 step 10) {
            val a = ref.speaking(t)
            val b = actual.speaking(t)
            total += a.size
            permutations.forEachIndexed { i, map ->
                cost[i] += maxOf(a.size,b.size) - b.count { map[it].digitToInt() in a }
            }
        }
        check(total > 0)
        return "DER=${cost.min()}/$total clusters=${actual.map { it.speaker }.filter { it != 0 }.distinct().size}"
    }

    private fun labels(id: String, offset: Long = 0): List<SpeakerTurn> {
        val names = mutableMapOf<String,Int>()
        val turns = runner.context.assets.open("$id.rttm").bufferedReader().useLines { lines ->
            lines.mapNotNull { row ->
                val fields = row.trim().split(Regex(" +"))
                val start = (fields[3].toDouble()*1000).roundToLong() - offset
                if (start >= 90000) return@mapNotNull null
                val end = minOf(90000L, start + (fields[4].toDouble()*1000).roundToLong())
                if (end <= 0) return@mapNotNull null
                SpeakerTurn(1,maxOf(0,start),end,names.getOrPut(fields[7]) { names.size + 1 })
            }.toList()
        }
        check(names.size in 1..3)
        return turns
    }

    // Run the previous and current post-processing on identical, unlabelled audio.
    @Test fun compareFragments() = runBlocking {
        val assets = runner.context.assets
        val original = assets.list("")!!.filter { it.endsWith(".wav") }
        val extra = assets.list("followup")!!.filter { it.endsWith(".wav") }
        check(original.size == 12 && extra.size == 6)
        val filesToTest = original + extra.map { "followup/$it" }
        for (path in filesToTest) {
            val name = path.substringAfterLast('/').removeSuffix(".wav")
            val offset = if (path.startsWith("followup/")) 90000L else 0L
            val ref = labels(name, offset)
            val file = files.newFile("${name}_$offset.wav")
            assets.open(path).use { input -> file.outputStream().use { input.copyTo(it) } }
            check(file.length() == 2880044L)
            val raw = FloatArray(91000*16)
            decodeAudio(file) { samples, start, _ -> samples.copyInto(raw, (start*16).toInt()) }
            val clusters = clusterSpeakers(dir,raw,.45f)
            val first = if (clusters.isEmpty()) emptyList() else clusters.adaptiveTurns(1,90000) {
                clusterSpeakers(dir,raw,.65f)
            }
            val current = recoverSpeech(app.assets,dir,raw,1,90000,first)
            val old = if (current === first) first else {
                val spans = speechRanges(app.assets,raw,1,90000)
                val vectors = speechVectors(dir,raw,spans)
                val previous = regroup(vectors,.4f)
                check(checkFragments(vectors,previous) == current)
                previous
            }
            val count = ref.map { it.speaker }.distinct().size
            report("compare $name offset=$offset ref=$count old " + score(ref,old) + " new " + score(ref,current))
        }
    }

    @Test fun meetings() = runBlocking {
        val assets = runner.context.assets
        val ids = assets.list("")!!.filter { it.endsWith(".rttm") }.sorted()
        check(ids.size == 12)
        for (name in ids) {
            val id = name.removeSuffix(".rttm")
            val file = files.newFile("$id.wav")
            assets.open(file.name).use { input -> file.outputStream().use { input.copyTo(it) } }
            check(file.length() == 2880044L)
            val ref = labels(id)
            val raw = FloatArray(91000 * 16)
            decodeAudio(file) { samples,start,_ -> samples.copyInto(raw,(start*16).toInt()) }
            val start = System.nanoTime()
            val group = clusterSpeakers(dir,raw,.45f)
            val base = if (group.isEmpty()) emptyList() else group.adaptiveTurns(1,90000) { clusterSpeakers(dir,raw,.65f) }
            val middle = System.nanoTime()
            val current = recoverSpeech(app.assets,dir,raw,1,90000,base)
            val finish = System.nanoTime()
            report("$id ms=${(middle-start)/1000000} extra=${(finish-middle)/1000000} recovered=${current !== base} covered=${coverage(base.filter {it.speaker>0})}")
            report("$id base " + score(ref,base))
            report("$id current " + score(ref,current))
            if (InstrumentationRegistry.getArguments().getString("compareDenoise") == "true") {
                val enhanced = FloatArray(raw.size)
                val denoiser = openDenoiser(app.assets)
                try {
                    decodeAudio(file) { samples, start, _ ->
                        val out = denoiser.run(samples.copyOf(samples.size+512),16000)
                        check(out.sampleRate == 16000 && out.samples.size >= samples.size)
                        out.samples.copyInto(enhanced,(start*16).toInt(),0,samples.size)
                    }
                } finally { denoiser.release() }
                report("$id gtcrn " + score(ref,clusterSpeakers(dir,enhanced,.45f).toTurns(1,90000)))
            }
            voices("$id legacy",ref,raw,true)
            voices("$id current",ref,raw,false)
        }
    }

    // 2.8.1 used the first four non-overlapping windows, skipping a full window on interruption.
    private fun originalWindows(turns: List<SpeakerTurn>, who: Int): List<SpeakerTurn> {
        val chosen = mutableListOf<SpeakerTurn>()
        for (turn in turns.filter { it.speaker==who }.sortedByDescending { it.endMs-it.startMs }) {
            var start = turn.startMs
            while (turn.endMs-start >= 1500) {
                val left = turn.endMs-start
                val end = start + if (left in 4001..5499) left/2 else minOf(4000L,left)
                if (turns.none { it.speaker!=who && it.startMs<end && it.endMs>start } &&
                    chosen.none { it.startMs<end && it.endMs>start }) {
                    chosen.add(turn.copy(startMs=start,endMs=end))
                    if (chosen.size==4) return chosen
                }
                start=end
            }
        }
        return chosen
    }

    // Use reference turns to isolate matching from diarization. Remove the true speaker for unknown trials.
    private fun voices(id: String, ref: List<SpeakerTurn>, signal: FloatArray, baseline: Boolean) {
        val engine = SpeakerEmbeddingExtractor(config = SpeakerEmbeddingExtractorConfig(
            model=File(dir,"camp.onnx").path,numThreads=2))
        try {
            fun samples(part: Long): Map<Int,List<VoiceSample>> {
                val spans = ref.mapNotNull {
                    val start = maxOf((part-1)*45000,it.startMs)
                    val end = minOf(part*45000,it.endMs)
                    if (end <= start) null else it.copy(recordingId=part,startMs=start,endMs=end)
                }
                return ref.map { it.speaker }.distinct().associateWith { who ->
                    val candidates = if (baseline) originalWindows(spans,who) else windows(spans,who,limit=8)
                    val buffers = candidates.associateWith { t ->
                        signal.copyOfRange((t.startMs*16).toInt(),(t.endMs*16).toInt())
                    }
                    val selected = if (baseline) buffers.filterValues { pcm ->
                        val audible = pcm.indices.step(320).count { start ->
                            (start until minOf(start+320,pcm.size)).any { kotlin.math.abs(pcm[it])>.01f }
                        }
                        audible >= 60 && audible*640 >= pcm.size
                    }.keys else bestSamples(buffers)
                    selected.mapNotNull { t ->
                        val pcm = buffers.getValue(t)
                        embedding(engine,pcm)?.let { VoiceSample(t,it) }
                    }
                }
            }
            val refs = samples(1).flatMap { (who, windows) -> windows.map { it.template(who.toLong(),false,1) } }
            for ((who,query) in samples(2)) {
                val truth = who.toLong()
                val guess = predict(query,refs)
                val others = refs.filter { it.personId != truth }
                val unknown = if (query.sumOf { it.turn.endMs-it.turn.startMs } < 3000 || others.isEmpty()) "missing"
                    else predict(query,others)?.source ?: "rejected"
                val outcome = when {
                    refs.none { it.personId == truth } || query.isEmpty() -> "missing"
                    guess == null -> "abstain"
                    guess.person == truth -> "correct"
                    else -> "wrong"
                }
                report("$id voice $who $outcome ${guess?.source} ${guess?.score} unknown=$unknown")
            }
        } finally { engine.release() }
    }

    @Test fun vadDoesNotExtendIntoSilence() = runBlocking {
        val signal = FloatArray(16 * 30000)
        check(speechRanges(app.assets,signal,1,30000).isEmpty())
        val file = files.newFile("voice.wav")
        app.assets.open("nature.wav").use { input -> file.outputStream().use { input.copyTo(it) } }
        decodeAudio(file) { samples, start, _ ->
            if (start < 8000) samples.copyInto(signal, (start*16).toInt(),0,minOf(samples.size, (8000-start).toInt()*16))
        }
        val spans = speechRanges(app.assets,signal,1,30000)
        report("Read-aloud followed by silence ends at ${spans.lastOrNull()?.endMs}")
        check(spans.isNotEmpty() && spans.last().endMs < 9500)
    }

    @Test fun transcription() = runBlocking {
        val file = files.newFile("123.m4a")
        app.assets.open("nature.wav").use { input -> file.outputStream().use { input.copyTo(it) } }
        fun normalize(s: String) = s.filter { it.isLetterOrDigit() }.replace("6","六")
        val ref = normalize(demoSegments.joinToString("") { it.text })
        for (denoise in listOf(false,true)) {
            val engine = LocalSpeechTranscriber(File(app.filesDir,"models/sense-voice-int8"),app.assets)
            val result = engine.transcribe(TranscriptionRequest(1,123,file.name,file.path,"audio/mp4",29320,reduceNoise=denoise))
            check(result is TranscriptionOutcome.Success)
            val text = normalize(result.segments.joinToString("") { it.text })
            var prev = IntArray(ref.length+1) { it }
            for (c in text) {
                val next = IntArray(prev.size)
                next[0] = prev[0]+1
                for (i in ref.indices) next[i+1] = minOf(next[i]+1,prev[i+1]+1,prev[i]+if (c==ref[i]) 0 else 1)
                prev = next
            }
            report("FLEURS denoise=$denoise CER=${prev.last()}/${ref.length}")
        }
    }
}
