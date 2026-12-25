package com.example.recordingmvp

import androidx.room.withTransaction
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun embedding(engine: SpeakerEmbeddingExtractor, pcm: FloatArray): FloatArray? {
    val stream = engine.createStream()
    try {
        stream.acceptWaveform(pcm, 16000)
        stream.inputFinished()
        if (!engine.isReady(stream)) return null
        return normalized(engine.compute(stream))?.takeIf { it.size == engine.dim() }
    } finally {
        stream.release()
    }
}

internal class VoiceMemory(
    private val db: RecordingDb, private val files: File,
    private val model: LocalTranscriptionModel, private val drain: Mutex
) {
    val people = db.people()
    private val speakers = db.speakers()

    private suspend fun extract(id: Long, ranges: List<SpeakerTurn>): List<VoiceSample> {
        if (ranges.isEmpty() || model.state.value != ModelState.Ready) return emptyList()
        val item = db.transcription().recording(id) ?: return emptyList()
        val audio = File(item.path)
        if (item.durationMs !in 1500L..3_600_000L || audio.name != "$id.m4a" ||
            !isRecordingFile(files, audio) || !hasSpeakerFiles(model.directory)) return emptyList()
        // Keep only selected windows, never a second full recording.
        val buffers = ranges.associateWith { FloatArray(((it.endMs - it.startMs) * 16).toInt()) }
        decodeAudio(audio) { samples, start, end ->
            for ((turn, pcm) in buffers) {
                if (turn.startMs >= end || turn.endMs <= start) continue
                val from = ((turn.startMs - start).coerceAtLeast(0) * 16).toInt()
                val offset = ((start - turn.startMs).coerceAtLeast(0) * 16).toInt()
                val length = minOf(samples.size - from, pcm.size - offset)
                if (length > 0) samples.copyInto(pcm, offset, from, from + length)
            }
        }
        val engine = SpeakerEmbeddingExtractor(config = SpeakerEmbeddingExtractorConfig(
            model = File(model.directory, "camp.onnx").path, numThreads = 2))
        try {
            return bestSamples(buffers).mapNotNull { turn ->
                currentCoroutineContext().ensureActive()
                embedding(engine, buffers.getValue(turn))?.let { VoiceSample(turn, it) }
            }
        } finally { engine.release() }
    }

    suspend fun retryUnknown(id: Long): String = withContext(Dispatchers.IO) {
        drain.withLock {
            if (people.hasEdits(id)) return@withLock "该录音已有人工修改，已保留原归属。"
            if (model.state.value != ModelState.Ready) return@withLock "请先安装说话人模型。"
            val before = people.matches(id).first().size
            recognize(id, people.snapshot(id))
            val count = people.matches(id).first().size - before
            if (count > 0) "新增 $count 个匹配或候选，点姓名核对。" else "没有新增匹配。请补充其他录音中的清晰声纹。"
        }
    }

    // Called while the engine mutex is already held.
    suspend fun recognize(id: Long, turns: List<SpeakerTurn>) {
        if (people.hasEdits(id)) return
        val refs = people.references(id, VOICE_VERSION)
        if (refs.isEmpty()) return
        val queries = extract(id, (1..3).flatMap { windows(turns, it, limit = 8) }).groupBy { it.turn.speaker }
        val predictions = queries.mapNotNull { (speaker, query) -> predict(query, refs)?.let { speaker to it } }
        db.withTransaction {
            if (db.transcription().recording(id) == null || people.hasEdits(id)) return@withTransaction
            val current = people.references(id, VOICE_VERSION)
            if (current.map { it.id }.toSet() != refs.map { it.id }.toSet()) return@withTransaction
            for ((speaker, result) in predictions) {
                people.suggest(SpeakerPersonMatch(id, speaker, result.person, result.source,
                    result.score, System.currentTimeMillis()))
            }
        }
    }

    suspend fun local(id: Long, who: Int, name: String) = db.withTransaction {
        speakers.rename(SpeakerName(id, who, name))
        if (people.match(id, who)?.matchSource != "MANUAL") people.unlink(id, who)
    }

    suspend fun assign(id: Long, who: Int, name: String, existing: Long?, learn: Boolean): Boolean {
        val link = db.withTransaction {
            val now = System.currentTimeMillis()
            val person = existing ?: people.create(Person(name = name, createdAt = now, updatedAt = now))
            if (people.match(id, who)?.personId != person) people.forgetGroup(id, who)
            people.clearName(id, who)
            SpeakerPersonMatch(id, who, person, "MANUAL", null, now).also { people.link(it) }
        }
        return !learn || learn(link, null)
    }

    suspend fun correct(turn: SpeakerTurn, consentFor: Long?): Boolean {
        val link = db.withTransaction {
            speakers.correct(turn.recordingId, turn.startMs, turn.endMs, turn.speaker)
            people.forgetConflict(turn.recordingId, turn.speaker, turn.startMs, turn.endMs)
            people.match(turn.recordingId, turn.speaker)
        }
        if (consentFor == null) return true
        return link != null && link.personId == consentFor && link.matchSource == "MANUAL" && learn(link, turn)
    }

    private suspend fun learn(link: SpeakerPersonMatch, correction: SpeakerTurn?): Boolean = try {
        withContext(Dispatchers.IO) {
            drain.withLock {
                val id = link.recordingId
                val turns = people.snapshot(id)
                val selection = if (correction == null) windows(turns, link.speaker, people.templates(link.personId), limit = 8)
                    else correctionWindows(turns, correction)
                val samples = extract(id, selection)
                db.withTransaction {
                    if (samples.isEmpty() || people.match(id, link.speaker) != link ||
                        people.snapshot(id) != turns) return@withTransaction false
                    val now = System.currentTimeMillis()
                    samples.forEach { people.add(it.template(link.personId, correction != null, now)) }
                    people.prune(excessTemplates(people.templates(link.personId)))
                    true
                }
            }
        }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        false
    } catch (_: LinkageError) {
        false
    }
}
