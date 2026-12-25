package com.example.recordingmvp

import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TranscriptionRepositoryTest {
    @get:Rule
    val files = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
    private lateinit var db: RecordingDb
    private lateinit var repository: TranscriptionRepository
    private lateinit var recording: RecordingEntity
    private val success = TranscriptionOutcome.Success(listOf(
        TranscriptionSegmentDraft(1, 10, 20, "第二句"),
        TranscriptionSegmentDraft(0, 0, 10, "第一句")
    ))
    private val failure = TranscriptionOutcome.Failure(TranscriptionError.ENGINE_UNAVAILABLE, retryable = true)

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, RecordingDb::class.java).build()
        repository = TranscriptionRepository(db)
        val audio = files.newFile("1001.m4a").apply { writeText("test audio") }
        recording = RecordingEntity(
            id = 1001, title = "测试录音", fileName = audio.name, path = audio.path,
            mime = "audio/mp4", durationMs = 100, bytes = audio.length(), createdAt = 1, updatedAt = 1,
            status = "Saved", source = "测试"
        )
        runBlocking { db.recordings().insert(recording) }
    }

    @After
    fun tearDown() = db.close()

    @Test fun onlyNewNormalSaveTriggersTranscription() = runBlocking {
        val submitted = mutableListOf<Long>()
        val lifecycle = RecordingLifecycle(files.root, db.recordings(), db.library(), {}, TranscriptionExecutions()) {
            submitted.add(it)
        }
        suspend fun save(id: Long, recovery: Boolean) {
            val file = File(files.root, "$id.m4a")
            if (!file.exists()) InstrumentationRegistry.getInstrumentation().targetContext.assets.open("nature.wav")
                .use { input -> file.outputStream().use { input.copyTo(it) } }
            val done = CompletableDeferred<Unit>()
            withContext(kotlinx.coroutines.Dispatchers.Main) {
                lifecycle.session.value = Session(if (recovery) Stage.RecoverableInterrupted else Stage.Recording,
                    file = file, recovering = recovery)
                lifecycle.finalizeFile(file) { done.complete(Unit) }
            }
            withTimeout(10000) { done.await() }
            assertEquals(Stage.Saved, lifecycle.session.value.stage)
        }
        save(1005, false)
        save(1005, false)
        save(1006, true)
        assertEquals(listOf(1005L), submitted)
    }

    @Test fun fillOnlyMissingTimesOnUnchangedText() = runBlocking {
        assertTrue(coordinator { success }.runRequestedJob(recording.id, null))
        val line = repository.watchSuccessfulSegments(recording.id).first().first()
        val dao = db.transcription()
        assertEquals(0, dao.fillTimes(line.id, line.jobId, "已改", "0,1,1"))
        assertEquals(0, dao.fillTimes(line.id, line.jobId + 1, line.text, "0,1,1"))
        assertEquals(1, dao.fillTimes(line.id, line.jobId, line.text, "0,1,1"))
        assertEquals(0, dao.fillTimes(line.id, line.jobId, line.text, "0,1,2"))
        assertEquals(line.copy(timings = "0,1,1"), repository.watchSuccessfulSegments(recording.id).first().first())
    }

    @Test fun explicitRetrySkipsBackoffWithoutOpeningAnotherActiveChain() = runBlocking {
        val original = start()
        assertTrue(repository.fail(original, failure, 3))
        assertFalse(repository.retry(original.jobId, 4))
        val requests = coroutineScope {
            List(6) { async { repository.requestManual(recording.id, original.jobId, 4) } }.awaitAll()
        }
        assertEquals(setOf(original.jobId), requests.toSet())
        assertEquals(1, rowCount("AiJobEntity"))
        assertEquals(2, requireNotNull(repository.start(original.jobId, 4)).number)
    }

    @Test fun manualRequestExecutesOnlyTheSelectedRecording() = runBlocking {
        val otherId = recording.id + 1
        db.recordings().insert(recording.copy(id = otherId, fileName = "$otherId.m4a"))
        val queued = requireNotNull(repository.enqueue(otherId, 1))
        val coordinator = coordinator { request ->
            assertEquals(recording.id, request.recordingId)
            success
        }
        assertTrue(coordinator.runRequestedJob(recording.id, null))
        assertEquals(AiJobStatus.SUCCEEDED.name, repository.watchLatest(recording.id).first()?.status)
        assertEquals(AiJobStatus.QUEUED.name, db.transcription().job(queued)?.status)
        assertFalse(coordinator.runRequestedJob(recording.id, null))
    }

    @Test fun onlyCommittedSpeechEnablesSeparationAndRetryUsesChosenLanguage() = runBlocking {
        val first = coordinator { request ->
            assertEquals("zh", request.language.code)
            failure
        }
        assertFalse(first.runRequestedJob(recording.id, null))
        val failed = requireNotNull(repository.watchLatest(recording.id).first())
        assertEquals(AiJobStatus.FAILED.name, failed.status)
        val retry = coordinator { request ->
            assertEquals("auto", request.language.code)
            assertTrue(request.reduceNoise)
            success
        }
        assertTrue(retry.runRequestedJob(recording.id, failed.id, SpeechLanguage.Auto))
    }

    @Test fun requestedTranscriptionDefaultsToDenoiseAndAllowsOptOutOnRetry() = runBlocking {
        val first = coordinator { request ->
            assertTrue(request.reduceNoise)
            failure
        }
        assertFalse(first.runRequestedJob(recording.id, null))
        val failed = requireNotNull(repository.watchLatest(recording.id).first())
        val retry = coordinator { request ->
            assertFalse(request.reduceNoise)
            success
        }
        assertTrue(retry.runRequestedJob(recording.id, failed.id, reduceNoise = false))
    }

    @Test fun emptyOrRejectedTranscriptNeverEnablesSeparation() = runBlocking {
        val empty = coordinator { TranscriptionOutcome.Success(emptyList()) }
        assertFalse(empty.runRequestedJob(recording.id, null))
        val job = requireNotNull(repository.watchLatest(recording.id).first())
        assertEquals(AiJobStatus.SUCCEEDED.name, job.status)
        val invalid = coordinator { TranscriptionOutcome.Success(listOf(TranscriptionSegmentDraft(1, 0, 1, "字"))) }
        assertFalse(invalid.runRequestedJob(recording.id, job.id))
        assertEquals(AiJobStatus.FAILED.name, repository.watchLatest(recording.id).first()?.status)
    }

    @Test fun manualRequestPersistsQueuedJobBeforeWaitingForEngine() = runBlocking {
        val busyEngine = Mutex(locked = true)
        val worker = async { coordinator(drain = busyEngine) { success }.runRequestedJob(recording.id, null) }
        try {
            val queued = withTimeout(10_000) { repository.watchLatest(recording.id).first { it != null } }
            assertEquals(AiJobStatus.QUEUED.name, queued?.status)
            assertFalse(worker.isCompleted)
        } finally {
            busyEngine.unlock()
        }
        assertTrue(withTimeout(10_000) { worker.await() })
    }

    @Test fun bundledGtcrnReducesRumbleAndKeepsPartialFinalFrame() {
        val engine = openDenoiser(InstrumentationRegistry.getInstrumentation().targetContext.assets)
        try {
            for (length in listOf(32013, 116408, 192000)) {
                val original = FloatArray(length) { (.12 * kotlin.math.sin(it * .01178)).toFloat() }
                val input = original.copyOf()
                val output = enhanceSpeech(input, engine)
                assertArrayEquals(original, input, 0f)
                assertEquals(length, output.size)
                assertTrue(output.all { it.isFinite() })
                assertFalse(output.contentEquals(reduceRumble(input)))
                assertTrue(output.sumOf { it.toDouble() * it } < input.sumOf { it.toDouble() * it })
            }
        } finally {
            engine.release()
        }
    }

    @Test fun localTranscriberReportsMissingModelWithoutLoadingNativeCode() = runBlocking {
        val transcriber = LocalSpeechTranscriber(files.root, InstrumentationRegistry.getInstrumentation().targetContext.assets)
        val outcome = transcriber.transcribe(TranscriptionRequest(
            1, recording.id, recording.fileName, recording.path, recording.mime, recording.durationMs
        ))
        assertEquals(TranscriptionOutcome.Failure(TranscriptionError.ENGINE_UNAVAILABLE, retryable = true), outcome)
    }

    @Test fun restartedRepositoryRecoversInterruptedAttempt() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val path = files.root.resolve("recovery.db").path
        db.close()
        db = Room.databaseBuilder(context, RecordingDb::class.java, path).build()
        db.recordings().insert(recording)
        repository = TranscriptionRepository(db)
        val first = start()
        db.close()
        db = Room.databaseBuilder(context, RecordingDb::class.java, path).build()
        val startup = TranscriptionRepository.Startup(db)
        val restarted = startup.repository
        assertEquals(1, startup.recoverInterruptedJobs(3))
        val recovered = requireNotNull(restarted.watchLatest(recording.id).first())
        assertEquals(AiJobStatus.FAILED.name, recovered.status)
        assertEquals(1, recovered.attemptCount)
        assertEquals(2L, recovered.startedAt)
        assertEquals(3L, recovered.finishedAt)
        assertEquals("ENGINE_UNAVAILABLE", recovered.errorCode)
        assertEquals(TranscriptionError.ENGINE_UNAVAILABLE.displayMessage, recovered.errorMessage)
        assertEquals(30_003L, recovered.availableAt)
        assertFalse(restarted.complete(first, success, 4))
        assertFalse(restarted.fail(first, failure, 4))
        assertEquals(0, rowCount("TranscriptSegmentEntity"))
        assertEquals(0, startup.recoverInterruptedJobs(5))
        assertEquals(recovered, restarted.watchLatest(recording.id).first())

        assertFalse(restarted.retry(first.jobId, 30_002))
        assertTrue(restarted.retry(first.jobId, 30_003))
        val second = requireNotNull(restarted.start(first.jobId, 30_003))
        assertEquals(2, second.number)
        assertFalse(restarted.complete(first, success, 30_004))
        assertEquals(1, startup.recoverInterruptedJobs(30_004))
        assertEquals(90_004L, db.transcription().job(second.jobId)?.availableAt)
        assertTrue(restarted.retry(second.jobId, 90_004))
        assertEquals(3, requireNotNull(restarted.start(second.jobId, 90_004)).number)

        assertEquals(1, startup.recoverInterruptedJobs(90_005))
        val exhausted = requireNotNull(restarted.watchLatest(recording.id).first())
        assertEquals(AiJobStatus.FAILED.name, exhausted.status)
        assertEquals(3, exhausted.attemptCount)
        assertNull(exhausted.availableAt)
        assertFalse(restarted.retry(exhausted.id, 190_000))
        assertEquals(exhausted.id, restarted.enqueue(recording.id, 190_000))
        assertEquals(1, rowCount("AiJobEntity"))
    }

    @Test fun recoveryLeavesOtherStatusesAndTaskTypesUntouched() = runBlocking {
        val interrupted = start()
        val dao = db.transcription()
        val untouched = AiJobStatus.entries.filter { it != AiJobStatus.PROCESSING }.map { status ->
            AiJobEntity(recordingId = recording.id, type = "TRANSCRIPTION", status = status.name,
                createdAt = 1, updatedAt = 1)
        } + AiJobEntity(recordingId = recording.id, type = "ANOTHER_TYPE",
            status = AiJobStatus.PROCESSING.name, attemptCount = 1, createdAt = 1, updatedAt = 1)
        val inserted = untouched.map { it.copy(id = dao.insertJob(it)) }

        assertEquals(1, TranscriptionRepository.Startup(db).recoverInterruptedJobs(3))
        assertEquals(AiJobStatus.FAILED.name, dao.job(interrupted.jobId)?.status)
        assertEquals(inserted, inserted.map { dao.job(it.id) })
    }

    @Test fun deletingRecordingCancelsActiveExecution() = runBlocking {
        assertTrue(repository.complete(start(), success, 3))
        val executions = TranscriptionExecutions()
        val positions = PlaybackPositions()
        val position = positions.forRecording(recording)
        val lifecycle = RecordingLifecycle(files.root, db.recordings(), db.library(), positions::remove, executions)
        val started = CompletableDeferred<TranscriptionAttempt>()
        val listed = CompletableDeferred<Unit>()
        val refreshed = async {
            db.recordings().watch().onEach { if (recording in it) listed.complete(Unit) }.first { it.isEmpty() }
        }
        val worker = launch {
            executions.track(recording.id) {
                val attempt = start(4)
                started.complete(attempt)
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        assertNull(db.recordings().byName(recording.fileName))
                        assertNull(db.transcription().job(attempt.jobId))
                    }
                }
            }
        }
        try {
            val attempt = withTimeout(10_000) {
                listed.await()
                started.await()
            }
            assertNull(lifecycle.deleteSavedRecording(recording))
            assertFalse(File(recording.path).exists())
            withTimeout(10_000) {
                worker.join()
                refreshed.await()
            }
            assertTrue(worker.isCancelled)
            assertNotSame(position, positions.forRecording(recording))
            assertEquals(0, rowCount("AiJobEntity"))
            assertEquals(0, rowCount("TranscriptSegmentEntity"))
            assertFalse(repository.complete(attempt, success, 6))
            assertFalse(repository.fail(attempt, failure, 6))
            // Even a worker registering after the cancellation cannot claim the deleted task.
            assertNull(executions.track(recording.id) { repository.start(attempt.jobId, 7) })
        } finally {
            worker.cancelAndJoin()
            refreshed.cancelAndJoin()
        }
    }

    @Test fun zeroRowDeleteAndDatabaseFailureLeaveExecutionActive() = runBlocking {
        val attempt = start()
        val executions = TranscriptionExecutions()
        val positions = PlaybackPositions()
        val position = positions.forRecording(recording)
        val lifecycle = RecordingLifecycle(files.root, db.recordings(), db.library(), positions::remove, executions)
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            executions.track(recording.id) { awaitCancellation() }
        }
        try {
            val sql = db.openHelper.writableDatabase
            for (outcome in listOf("IGNORE", "ABORT, 'test row deletion failure'")) {
                sql.execSQL("""
                    CREATE TRIGGER reject_recording_delete BEFORE DELETE ON RecordingEntity
                    BEGIN SELECT RAISE($outcome); END
                """.trimIndent())
                assertEquals("录音文件已移除，记录删除失败，请重试。",
                    lifecycle.deleteSavedRecording(recording))
                assertFalse(File(recording.path).exists())
                assertEquals(recording, db.recordings().byName(recording.fileName))
                assertEquals(AiJobStatus.PROCESSING.name, db.transcription().job(attempt.jobId)?.status)
                assertTrue(worker.isActive)
                assertSame(position, positions.forRecording(recording))
                sql.execSQL("DROP TRIGGER reject_recording_delete")
            }
        } finally {
            worker.cancelAndJoin()
        }
    }

    @Test fun finishedExecutionUnregistersAndCancellationIsScopedToTheRecording() = runBlocking {
        val executions = TranscriptionExecutions()
        assertEquals(42, executions.track(recording.id) { 42 })
        assertEquals(0, executions.cancelRecording(recording.id))

        val otherId = recording.id + 1
        val other = launch(start = CoroutineStart.UNDISPATCHED) {
            executions.track(otherId) { awaitCancellation() }
        }
        val current = launch(start = CoroutineStart.UNDISPATCHED) {
            executions.track(recording.id) { awaitCancellation() }
        }
        try {
            assertEquals(0, executions.cancelRecording(-1))
            assertEquals(1, executions.cancelRecording(recording.id))
            current.join()
            assertTrue(current.isCancelled)
            assertTrue(other.isActive)
            assertEquals(0, executions.cancelRecording(recording.id))
        } finally {
            current.cancelAndJoin()
            other.cancelAndJoin()
        }
        assertEquals(0, executions.cancelRecording(otherId))
    }

    @Test fun playbackCleanupFailureCannotChangeCommittedDeletion() = runBlocking {
        val executions = TranscriptionExecutions()
        val lifecycle = RecordingLifecycle(files.root, db.recordings(), db.library(),
            { error("test playback cleanup failure") }, executions)
        lifecycle.session.value = Session(stage = Stage.Saved, result = recording)
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            executions.track(recording.id) { awaitCancellation() }
        }
        try {
            assertNull(lifecycle.deleteSavedRecording(recording))
            withTimeout(10_000) { worker.join() }
            assertTrue(worker.isCancelled)
            assertNull(db.recordings().byName(recording.fileName))
            assertFalse(File(recording.path).exists())
            assertEquals(Stage.Idle, lifecycle.session.value.stage)
        } finally {
            worker.cancelAndJoin()
        }
    }

    @Test fun coordinatorWaitsForOneStartupScanThenPublishesOrderedSegments() = runBlocking {
        val jobId = requireNotNull(repository.enqueue(recording.id, 1))
        val releaseStartup = CompletableDeferred<Unit>()
        val waitingForStartup = CompletableDeferred<Unit>()
        var recoveryRuns = 0
        val startup = async(start = CoroutineStart.LAZY) {
            releaseStartup.await()
            val opening = TranscriptionRepository.Startup(db)
            opening.recoverInterruptedJobs(2)
            recoveryRuns++
            opening.repository
        }
        val requests = mutableListOf<TranscriptionRequest>()
        val coordinator = TranscriptionCoordinator(
            { waitingForStartup.complete(Unit); startup.await() }, TranscriptionExecutions(),
            Mutex(), files.root, SpeechTranscriber { request -> requests += request; success }, { 3 }
        )
        val drain = async { coordinator.runDueJobsOnce() }
        try {
            withTimeout(10_000) { waitingForStartup.await() }
            assertEquals(AiJobStatus.QUEUED.name, db.transcription().job(jobId)?.status)
            assertFalse(drain.isCompleted)
            assertTrue(requests.isEmpty())
            releaseStartup.complete(Unit)
            assertEquals(1, withTimeout(10_000) { drain.await() })
            assertEquals(0, coordinator.runDueJobsOnce())
            assertEquals(1, recoveryRuns)
            assertEquals(listOf(TranscriptionRequest(jobId, recording.id, recording.fileName,
                recording.path, recording.mime, recording.durationMs)), requests)
            assertEquals(AiJobStatus.SUCCEEDED.name, db.transcription().job(jobId)?.status)
            assertEquals(listOf("第一句", "第二句"),
                repository.watchSuccessfulSegments(recording.id).first().map { it.text })
        } finally {
            drain.cancelAndJoin()
            startup.cancelAndJoin()
        }
    }

    @Test fun coordinatorRetriesFromFinishTimeAndStopsAtAttemptLimit() = runBlocking {
        val jobId = requireNotNull(repository.enqueue(recording.id, 1))
        var now = 10L
        var calls = 0
        val coordinator = coordinator(clock = { now }) {
            calls++
            now += 100L
            failure
        }
        assertEquals(1, coordinator.runDueJobsOnce())
        val first = requireNotNull(db.transcription().job(jobId))
        assertEquals(AiJobStatus.FAILED.name, first.status)
        assertEquals(1, first.attemptCount)
        assertEquals(30_110L, first.availableAt)
        now = 30_109
        assertEquals(0, coordinator.runDueJobsOnce())
        assertEquals(first, db.transcription().job(jobId))
        now = 30_110
        assertEquals(1, coordinator.runDueJobsOnce())
        val second = requireNotNull(db.transcription().job(jobId))
        assertEquals(2, second.attemptCount)
        assertEquals(90_210L, second.availableAt)
        now = 90_210
        assertEquals(1, coordinator.runDueJobsOnce())
        now = 200_000
        assertEquals(0, coordinator.runDueJobsOnce())
        val exhausted = requireNotNull(db.transcription().job(jobId))
        assertEquals(AiJobStatus.FAILED.name, exhausted.status)
        assertEquals(3, exhausted.attemptCount)
        assertNull(exhausted.availableAt)
        assertEquals(3, calls)
        assertEquals(1, rowCount("AiJobEntity"))
    }

    @Test fun permanentEngineFailureAndMissingAudioDoNotRetry() = runBlocking {
        val unavailable = recording.copy(id = 1002, fileName = "1002.m4a", path = files.root.resolve("1002.m4a").path)
        db.recordings().insert(unavailable)
        val permanentId = requireNotNull(repository.enqueue(recording.id, 1))
        val missingId = requireNotNull(repository.enqueue(unavailable.id, 1))
        var now = 2L
        val requests = mutableListOf<Long>()
        val coordinator = coordinator(clock = { now }) { request ->
            requests += request.recordingId
            failure.copy(retryable = false)
        }
        assertEquals(2, coordinator.runDueJobsOnce())
        now = 100_000
        assertEquals(0, coordinator.runDueJobsOnce())
        for ((id, error) in listOf(permanentId to TranscriptionError.ENGINE_UNAVAILABLE,
            missingId to TranscriptionError.AUDIO_UNAVAILABLE)) {
            val job = requireNotNull(db.transcription().job(id))
            assertEquals(AiJobStatus.FAILED.name, job.status)
            assertEquals(error.name, job.errorCode)
            assertEquals(error.displayMessage, job.errorMessage)
            assertEquals(1, job.attemptCount)
            assertNull(job.availableAt)
        }
        assertEquals(listOf(recording.id), requests)
        assertEquals(0, rowCount("TranscriptSegmentEntity"))
    }

    @Test fun concurrentDrainsShareOneExecutionAndIgnoreJobsOutsideFirstSnapshot() = runBlocking {
        val jobId = requireNotNull(repository.enqueue(recording.id, 1))
        val mutex = Mutex()
        val executing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async {
            coordinator(drain = mutex) {
                executing.complete(Unit)
                release.await()
                success
            }.runDueJobsOnce()
        }
        val secondAudio = files.newFile("1002.m4a").apply { writeText("test audio") }
        val secondRecording = recording.copy(id = 1002, fileName = secondAudio.name, path = secondAudio.path)
        try {
            withTimeout(10_000) { executing.await() }
            db.recordings().insert(secondRecording)
            val secondId = requireNotNull(repository.enqueue(secondRecording.id, 1))
            val secondEntered = CompletableDeferred<Unit>()
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                TranscriptionCoordinator(
                    { assertTrue(release.isCompleted); repository }, TranscriptionExecutions(), mutex,
                    files.root, SpeechTranscriber { request ->
                        assertEquals(secondId, request.jobId)
                        secondEntered.complete(Unit)
                        success
                    }, { 2 }
                ).runDueJobsOnce()
            }
            assertFalse(secondEntered.isCompleted)
            assertNull(repository.start(jobId, 2))
            release.complete(Unit)
            assertEquals(1, withTimeout(10_000) { first.await() })
            assertEquals(1, withTimeout(10_000) { second.await() })
            assertEquals(1, db.transcription().job(jobId)?.attemptCount)
            assertEquals(1, db.transcription().job(secondId)?.attemptCount)
        } finally {
            first.cancelAndJoin()
        }
    }

    @Test fun coordinatorDeletionCancelsEngineAndRejectsLateCompletion() = runBlocking {
        val jobId = requireNotNull(repository.enqueue(recording.id, 1))
        val executions = TranscriptionExecutions()
        val lifecycle = RecordingLifecycle(files.root, db.recordings(), db.library(),
            PlaybackPositions()::remove, executions)
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val worker = launch {
            coordinator(executions = executions) {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } catch (_: CancellationException) {
                    withContext(NonCancellable) {
                        assertFalse(repository.complete(TranscriptionAttempt(jobId, 1), success, 4))
                        assertFalse(repository.fail(TranscriptionAttempt(jobId, 1), failure, 4))
                    }
                    cancelled.complete(Unit)
                    success
                }
            }.runDueJobsOnce()
        }
        try {
            withTimeout(10_000) { started.await() }
            assertNull(lifecycle.deleteSavedRecording(recording))
            withTimeout(10_000) {
                cancelled.await()
                worker.join()
            }
            assertTrue(worker.isCancelled)
            assertEquals(0, rowCount("AiJobEntity"))
            assertEquals(0, rowCount("TranscriptSegmentEntity"))
            assertEquals(0, executions.cancelRecording(recording.id))
        } finally {
            worker.cancelAndJoin()
        }
    }

    @Test fun engineCancellationPropagatesAndDoesNotLeaveAProcessingTask() = runBlocking {
        val jobId = requireNotNull(repository.enqueue(recording.id, 1))
        try {
            coordinator { throw CancellationException("test engine cancellation") }.runDueJobsOnce()
            fail("Expected cancellation")
        } catch (_: CancellationException) {
            val job = requireNotNull(db.transcription().job(jobId))
            assertEquals(AiJobStatus.CANCELLED.name, job.status)
            assertEquals(1, job.attemptCount)
            assertNull(job.errorCode)
            assertNull(job.availableAt)
        }
    }

    private fun coordinator(
        executions: TranscriptionExecutions = TranscriptionExecutions(),
        drain: Mutex = Mutex(),
        clock: () -> Long = { 2 },
        engine: SpeechTranscriber
    ) = TranscriptionCoordinator({ repository }, executions, drain, files.root, engine, clock)

    @Test fun concurrentEnqueueReusesQueuedWaitingAndProcessingJob() = runBlocking {
        val ids = coroutineScope {
            List(8) { async { repository.enqueue(recording.id, 1) } }.awaitAll()
        }
        val id = requireNotNull(ids.first())
        assertEquals(setOf(id), ids.toSet())
        assertTrue(repository.waitForResource(id, 2))
        assertEquals(id, repository.enqueue(recording.id, 3))
        val attempts = coroutineScope { List(4) { async { repository.start(id, 4) } }.awaitAll() }
        assertEquals(listOf(TranscriptionAttempt(id, 1)), attempts.filterNotNull())
        assertEquals(id, repository.enqueue(recording.id, 5))
        assertEquals(1, rowCount("AiJobEntity"))
        assertNull(repository.enqueue(recording.id + 1, 5))
    }

    @Test fun searchMatchesTitleAndEarliestVisibleSegmentOnly() = runBlocking {
        suspend fun search(term: String) = db.library().search(searchPattern(term)).first()
        val title = search("测试").single()
        assertEquals(recording, title.record)
        assertNull(title.hit)
        val first = start()
        val draft = TranscriptionOutcome.Success(listOf(
            TranscriptionSegmentDraft(0, 10, 20, "测试第一句"),
            TranscriptionSegmentDraft(1, 30, 40, "测试第二句%_!")
        ))
        assertTrue(repository.complete(first, draft, 3))
        val hit = requireNotNull(search("测试").single().hit)
        assertEquals(10L, hit.startMs)
        assertEquals("测试第一句", hit.text)
        for (term in listOf("%", "_", "!", "第二句")) {
            assertEquals(30L, search(term).single().hit?.startMs)
        }
        val next = start(5)
        db.transcription().insertSegments(listOf(
            TranscriptSegmentEntity(jobId = next.jobId, sequence = 0, startMs = 0,
                endMs = 10, text = "草稿", createdAt = 6)
        ))
        assertTrue(search("草稿").isEmpty())
        assertTrue(repository.fail(next, failure, 7))
        assertTrue(search("草稿").isEmpty())
        assertEquals(hit, search("第一句").single().hit)
        assertEquals(1, db.library().remove(recording.id, recording.fileName))
        assertTrue(search("测试").isEmpty())
        assertEquals(0, rowCount("TranscriptSegmentEntity"))
    }

    @Test fun successPublishesOrderedSegmentsAlongsideFinishedTask() = runBlocking {
        val attempt = start()
        assertTrue(repository.complete(attempt, success, 3))
        val latest = requireNotNull(repository.watchLatest(recording.id).first())
        assertEquals(AiJobStatus.SUCCEEDED.name, latest.status)
        assertEquals(1, latest.attemptCount)
        assertEquals(2L, latest.startedAt)
        assertEquals(3L, latest.finishedAt)
        assertEquals(listOf("第一句", "第二句"), repository.watchSuccessfulSegments(recording.id).first().map { it.text })
        assertFalse(repository.complete(attempt, success, 4))
        assertEquals(2, rowCount("TranscriptSegmentEntity"))
        val next = repository.enqueue(recording.id, 5)
        assertNotEquals(attempt.jobId, next)
        assertEquals(next, repository.watchLatest(recording.id).first()?.id)
        assertEquals(2, repository.watchSuccessfulSegments(recording.id).first().size)
    }

    @Test fun latestTaskAndLatestSuccessfulSegmentsFollowInsertionOrderAfterClockRollback() = runBlocking {
        val first = start(100)
        assertTrue(repository.complete(first, success, 102))
        val second = start(10)
        assertTrue(second.jobId > first.jobId)
        assertEquals(second.jobId, repository.watchLatest(recording.id).first()?.id)
        assertEquals(listOf(first.jobId, first.jobId),
            repository.watchSuccessfulSegments(recording.id).first().map { it.jobId })

        val laterSuccess = TranscriptionOutcome.Success(listOf(
            TranscriptionSegmentDraft(1, 10, 20, "新第二句"),
            TranscriptionSegmentDraft(0, 0, 10, "新第一句")
        ))
        assertTrue(repository.complete(second, laterSuccess, 12))
        assertEquals("新第一句", db.library().search(searchPattern("第一句")).first().single().hit?.text)
        assertEquals(listOf("新第一句", "新第二句"),
            repository.watchSuccessfulSegments(recording.id).first().map { it.text })
    }

    @Test fun failedSegmentInsertRollsBackStatusAndAllSegments() = runBlocking {
        val attempt = start()
        db.openHelper.writableDatabase.execSQL("""
            CREATE TRIGGER reject_second_segment BEFORE INSERT ON TranscriptSegmentEntity
            WHEN NEW.sequence = 1 BEGIN SELECT RAISE(ABORT, 'test segment failure'); END
        """.trimIndent())
        try {
            repository.complete(attempt, success, 3)
            fail("Expected the second insert to abort")
        } catch (_: SQLiteException) {
            assertEquals(AiJobStatus.PROCESSING.name, db.transcription().job(attempt.jobId)?.status)
            assertEquals(0, rowCount("TranscriptSegmentEntity"))
        }
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_second_segment")
        assertTrue(repository.complete(attempt, success, 4))
    }

    @Test fun recordingDeletionCascadesThroughCompletedAndRunningJobs() = runBlocking {
        assertTrue(repository.complete(start(), success, 3))
        val running = start(4)
        assertEquals(2, rowCount("AiJobEntity"))
        assertEquals(2, rowCount("TranscriptSegmentEntity"))
        assertEquals(1, db.library().remove(recording.id, recording.fileName))
        assertEquals(0, rowCount("RecordingEntity"))
        assertEquals(0, rowCount("AiJobEntity"))
        assertEquals(0, rowCount("TranscriptSegmentEntity"))
        assertFalse(repository.complete(running, success, 6))
        assertFalse(repository.fail(running, failure, 6))
        assertNull(repository.enqueue(recording.id, 6))
        assertEquals(0, rowCount("AiJobEntity"))
        assertEquals(0, rowCount("TranscriptSegmentEntity"))
    }

    @Test fun deletedJobCannotWriteBackEvenIfRecordingStillExists() = runBlocking {
        val attempt = start()
        db.openHelper.writableDatabase.execSQL("DELETE FROM AiJobEntity WHERE id = ?", arrayOf(attempt.jobId))
        val replacement = start(3)
        assertNotEquals(attempt.jobId, replacement.jobId)
        assertFalse(repository.complete(attempt, success, 5))
        assertEquals(1, rowCount("RecordingEntity"))
        assertEquals(1, rowCount("AiJobEntity"))
        assertEquals(0, rowCount("TranscriptSegmentEntity"))
    }

    @Test fun cancelledOrWrongAttemptCannotPublish() = runBlocking {
        val attempt = start()
        assertFalse(repository.complete(attempt.copy(number = 0), success, 3))
        assertTrue(repository.cancel(attempt.jobId, 4))
        assertFalse(repository.complete(attempt, success, 5))
        assertFalse(repository.fail(attempt, failure, 5))
        assertNull(repository.start(attempt.jobId, 6))
        assertEquals(AiJobStatus.CANCELLED.name, db.transcription().job(attempt.jobId)?.status)
        assertEquals(0, rowCount("TranscriptSegmentEntity"))
    }

    @Test fun retryRespectsBackoffAndRejectsOldAttemptAfterASecondStart() = runBlocking {
        val first = start()
        assertTrue(repository.fail(first, failure, 3))
        val failed = requireNotNull(db.transcription().job(first.jobId))
        assertEquals("ENGINE_UNAVAILABLE", failed.errorCode)
        assertEquals(TranscriptionError.ENGINE_UNAVAILABLE.displayMessage, failed.errorMessage)
        assertEquals(3L, failed.finishedAt)
        assertEquals(30_003L, failed.availableAt)
        assertEquals(first.jobId, repository.enqueue(recording.id, 4))
        assertEquals(1, rowCount("AiJobEntity"))
        assertEquals(failed, db.transcription().job(first.jobId))
        assertFalse(repository.retry(first.jobId, 30_002))
        assertNull(repository.start(first.jobId, 30_002))
        assertEquals(first.jobId, repository.enqueue(recording.id, 30_003))
        assertEquals(failed, db.transcription().job(first.jobId))
        assertTrue(repository.retry(first.jobId, 30_003))
        assertTrue(repository.waitForResource(first.jobId, 30_003))
        assertTrue(repository.requeueWaiting(first.jobId, 30_003))
        assertNull(repository.start(first.jobId, 30_002))
        val second = requireNotNull(repository.start(first.jobId, 30_003))
        assertEquals(2, second.number)
        assertFalse(repository.complete(first, success, 30_004))
        assertFalse(repository.fail(first, failure, 30_004))
        assertTrue(repository.fail(second, failure, 30_005))
        assertFalse(repository.retry(first.jobId, 90_004))
        assertTrue(repository.retry(first.jobId, 90_005))
        val third = requireNotNull(repository.start(first.jobId, 90_005))
        assertEquals(3, third.number)
        assertTrue(repository.fail(third, failure, 90_006))
        assertNull(db.transcription().job(first.jobId)?.availableAt)
        assertFalse(repository.retry(first.jobId, 190_000))
        assertEquals(first.jobId, repository.enqueue(recording.id, 190_000))
        assertEquals(1, rowCount("AiJobEntity"))
        assertEquals(3, db.transcription().job(first.jobId)?.attemptCount)
        assertEquals(AiJobStatus.FAILED.name, db.transcription().job(first.jobId)?.status)
    }

    @Test fun permanentFailureAndAnotherActiveJobBlockRetry() = runBlocking {
        val first = start()
        assertTrue(repository.fail(first, failure, 3))
        // An older app could create an active job alongside a failed one.
        val secondId = db.transcription().insertJob(AiJobEntity(
            recordingId = recording.id, type = "TRANSCRIPTION", status = AiJobStatus.QUEUED.name,
            createdAt = 4, updatedAt = 4
        ))
        val second = requireNotNull(repository.start(secondId, 5))
        assertEquals(second.jobId, repository.enqueue(recording.id, 30_003))
        assertFalse(repository.retry(first.jobId, 30_003))
        assertTrue(repository.fail(second, failure.copy(retryable = false), 30_004))
        assertNull(db.transcription().job(second.jobId)?.availableAt)
        assertFalse(repository.retry(second.jobId, 30_005))
        assertEquals(second.jobId, repository.enqueue(recording.id, 30_005))
        assertEquals(2, rowCount("AiJobEntity"))
        assertTrue(repository.retry(first.jobId, 30_005))
    }

    @Test fun profilesMergeSearchAndDeleteOnlyChosenSample() = runBlocking {
        val dao = db.people()
        val from = dao.create(Person(name = "旧", createdAt = 1, updatedAt = 2))
        val to = dao.create(Person(name = "新", createdAt = 1, updatedAt = 2))
        assertEquals(1, dao.edit(to, "目标", "同学", "学校", 1, "FOCUS", 9))
        dao.link(SpeakerPersonMatch(1001, 1, from, "MANUAL", null, 1))
        val turn = SpeakerTurn(1001, 0, 3000, 1)
        db.speakers().insert(listOf(turn))
        dao.add(VoiceSample(turn, floatArrayOf(1f)).template(from, false, 1))
        val engine = coordinator { request ->
            assertTrue(request.reduceNoise)
            success
        }
        assertTrue(engine.runRequestedJob(1001, null, reduceNoise = true))
        dao.merge(from, to)
        val row = dao.list().first().single()
        assertEquals("目标", row.name)
        assertEquals("同学", row.note)
        assertEquals("学校", row.tags)
        assertEquals(1, row.color)
        assertEquals("FOCUS", dao.matches(1001).first().single().preference)
        assertEquals(1, row.recordings)
        val hit = dao.lines(to, searchPattern("第二句")).first().single()
        assertEquals(10L, hit.startMs)
        assertEquals(hit.speaker, hit.turns.speakerAt(hit.startMs, hit.endMs))
        db.speakers().correct(1001, 10, 20, 2)
        val corrected = dao.lines(to, searchPattern("第二句")).first().single()
        assertNotEquals(corrected.speaker, corrected.turns.speakerAt(10, 20))
        val sample = dao.samples(to).first().single()
        assertEquals(0, dao.removeSample(from, sample.id))
        assertEquals(1, dao.removeSample(to, sample.id))
        assertEquals(0, dao.list().first().single().samples)
        assertEquals(to, dao.match(1001, 1)?.personId)
        assertEquals(2, rowCount("TranscriptSegmentEntity"))
        assertTrue(File(recording.path).isFile)
    }

    @Test fun personLifecycleAndIndependentCascades() = runBlocking {
        val dao = db.people()
        val memory = VoiceMemory(db, files.root, LocalTranscriptionModel(files.root, this, true), Mutex())
        assertTrue(repository.complete(start(), success, 3))
        assertTrue(memory.assign(1001, 1, "同名", null, false))
        assertFalse(memory.assign(1001, 2, "同名", null, true))
        val link = requireNotNull(dao.match(1001, 1))
        val person = link.personId
        val other = requireNotNull(dao.match(1001, 2)).personId
        assertNotEquals(person, other)
        assertTrue(dao.templates(person).isEmpty())
        dao.suggest(link.copy(personId = other, matchSource = "AUTO"))
        assertEquals(link, dao.match(1001, 1))
        dao.rename(person, "新名", 12)
        assertEquals("新名", dao.matches(1001).first().single { it.match.personId == person }.name)
        db.recordings().insert(recording.copy(id = 1002, fileName = "1002.m4a"))
        dao.link(link.copy(recordingId = 1002, matchSource = "AUTO"))
        for (id in listOf(1001L, 1002L)) {
            val sample = VoiceSample(SpeakerTurn(id, 0, 2200, 1), floatArrayOf(1f, 0f))
            dao.add(sample.template(person, false, 1))
            dao.add(sample.template(person, true, 2))
        }
        assertEquals(2, dao.templates(person).size)
        assertTrue(dao.templates(person).all { it.source == "MANUAL_CORRECTION" })
        assertEquals(2, dao.recordings(person).first().size)
        db.library().remove(1002, "1002.m4a")
        assertEquals(1001L, dao.templates(person).single().recordingId)
        assertNull(dao.match(1002, 1))
        assertEquals(1, dao.list().first().single { it.id == person }.recordings)
        assertEquals(1, dao.remove(person))
        assertNull(dao.match(1001, 1))
        assertTrue(dao.templates(person).isEmpty())
        assertEquals(2, rowCount("TranscriptSegmentEntity"))
        assertTrue(File(recording.path).isFile)
        assertNotNull(db.transcription().recording(1001))
        assertNotNull(dao.match(1001, 2))
    }

    @Test fun bundledAssetsInstallOfflineAndRunNativeExtractor() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = LocalTranscriptionModel(files.root, this, true) { context.assets.open(it) }
        assertEquals(ModelState.Missing, model.state.first { it != ModelState.Checking })
        model.download()
        assertEquals(ModelState.Ready, model.state.first { it != ModelState.Installing })
        assertTrue(hasSpeakerFiles(model.directory))
        val camp = File(model.directory, "camp.onnx")
        assertEquals(28281139L, camp.length())
        assertEquals(1540506L, File(model.directory, "model.int8.onnx").length())
        assertEquals(11358L, File(model.directory, "LICENSE-campplus.txt").length())
        val engine = com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor(config =
            com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig(model = camp.path, numThreads = 2))
        try {
            val pcm = FloatArray(48000) { (.2 * kotlin.math.sin(it * .13)).toFloat() }
            val vector = requireNotNull(embedding(engine, pcm))
            assertEquals(engine.dim(), vector.size)
            assertEquals(1.0, vector.sumOf { it.toDouble() * it }, .0001)
        } finally { engine.release() }
        val reused = LocalTranscriptionModel(files.root, this, true) { error("must not reinstall") }
        assertEquals(ModelState.Ready, reused.state.first { it != ModelState.Checking })
        reused.download()
        assertEquals(ModelState.Ready, reused.state.value)
    }

    @Test fun syntheticAudioRegistersAndMatchesAcrossFilesWithoutLearningFromPredictions() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val model = LocalTranscriptionModel(files.root, this, true) { context.assets.open(it) }
        model.state.first { it != ModelState.Checking }
        model.download()
        assertEquals(ModelState.Ready, model.state.first { it != ModelState.Installing })
        // MediaExtractor sniffs the PCM WAV header. Keep the application's numeric file naming rule.
        val bytes = 16000 * 8 * 2
        val wav = java.nio.ByteBuffer.allocate(44 + bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray()).putInt(16)
        wav.putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
        wav.put("data".toByteArray()).putInt(bytes)
        repeat(bytes / 2) { wav.putShort((8000 * kotlin.math.sin(it * .13)).toInt().toShort()) }
        for (id in listOf(1002L, 1003L)) {
            val file = files.newFile("$id.m4a").apply { writeBytes(wav.array()) }
            db.recordings().insert(recording.copy(id = id, path = file.path, fileName = file.name, durationMs = 8000))
            db.speakers().insert(listOf(SpeakerTurn(id, 0, 8000, 1)))
        }
        val memory = VoiceMemory(db, files.root, model, Mutex())
        val dao = memory.people
        assertTrue(memory.assign(1002, 1, "测试", null, true))
        val person = requireNotNull(dao.match(1002, 1)).personId
        assertEquals(2, dao.templates(person).size)
        memory.recognize(1003, dao.snapshot(1003))
        assertEquals(person, dao.match(1003, 1)?.personId)
        assertEquals("AUTO", dao.match(1003, 1)?.matchSource)
        assertEquals(2, dao.templates(person).size)
        memory.local(1003, 1, "本地")
        memory.recognize(1003, dao.snapshot(1003))
        assertNull(dao.match(1003, 1))
        assertTrue(memory.assign(1002, 2, "纠正目标", null, false))
        val target = requireNotNull(dao.match(1002, 2)).personId
        assertTrue(memory.correct(SpeakerTurn(1002, 0, 4000, 2, true), target))
        assertEquals(1, dao.templates(person).size)
        assertEquals("MANUAL_CORRECTION", dao.templates(target).single().source)
    }

    @Test fun damagedAssetDoesNotInstall() = runBlocking {
        val model = LocalTranscriptionModel(files.root, this, true) { byteArrayOf(1).inputStream() }
        assertEquals(ModelState.Missing, model.state.first { it != ModelState.Checking })
        model.download()
        assertTrue(model.state.first { it != ModelState.Installing } is ModelState.Failed)
        assertFalse(hasSpeakerFiles(model.directory))
    }

    @Test fun speakerEditsSurviveRetranscriptionAndDeleteWithRecording() = runBlocking {
        val tasks = SpeakerTasks(db, TranscriptionExecutions(), Mutex(), this, files.root,
            LocalTranscriptionModel(files.root, this, true), InstrumentationRegistry.getInstrumentation().targetContext.assets) {}
        assertNull(tasks.claim(1001))
        assertTrue(repository.complete(start(), success, 3))
        val job = requireNotNull(tasks.claim(1001))
        assertNull(tasks.claim(1001))
        assertTrue(tasks.publish(job, listOf(SpeakerTurn(1001, 0, 20, 1))))
        assertNull(tasks.claim(1001))
        val dao = db.speakers()
        dao.rename(SpeakerName(1001, 2, "小张"))
        dao.correct(1001, 0, 10, 2)
        val revised = TranscriptionOutcome.Success(listOf(TranscriptionSegmentDraft(0, 1, 11, "新文字")))
        assertTrue(repository.complete(start(10), revised, 13))
        val hit = requireNotNull(db.library().search("%新文字%").first().single().hit)
        assertEquals(1L, hit.startMs)
        val detail = tasks.observe(1001).first()
        assertEquals("小张", detail.names.label(detail.turns.speakerAt(hit.startMs, 11)))
        assertEquals(0, detail.turns.speakerAt(30, 50))
        dao.correct(1001, 1, 11, 0)
        assertEquals(0, dao.turns(1001).first().speakerAt(1, 11))
        db.library().remove(1001, recording.fileName)
        assertEquals(0, rowCount("SpeakerTurn"))
        assertEquals(0, rowCount("SpeakerName"))
    }

    @Test fun interruptedCancelledAndDeletedSpeakerAttemptsCannotPublish() = runBlocking {
        val executions = TranscriptionExecutions()
        val tasks = SpeakerTasks(db, executions, Mutex(), this, files.root,
            LocalTranscriptionModel(files.root, this, true), InstrumentationRegistry.getInstrumentation().targetContext.assets) {}
        assertTrue(repository.complete(start(), success, 3))
        val turns = listOf(SpeakerTurn(1001, 0, 20, 1))
        val interrupted = requireNotNull(tasks.claim(1001))
        assertEquals(1, db.speakers().finish(null, AiJobStatus.FAILED.name, 5, "中断"))
        assertFalse(tasks.publish(interrupted, turns))
        val cancelled = requireNotNull(tasks.claim(1001))
        assertEquals(1, db.speakers().finish(cancelled, AiJobStatus.CANCELLED.name, 6, "取消"))
        assertFalse(tasks.publish(cancelled, turns))
        val late = requireNotNull(tasks.claim(1001))
        val running = launch(start = CoroutineStart.UNDISPATCHED) {
            executions.track(1001) { awaitCancellation() }
        }
        db.library().remove(1001, recording.fileName)
        assertEquals(1, executions.cancelRecording(1001))
        running.join()
        assertTrue(running.isCancelled)
        assertFalse(tasks.publish(late, turns))
        assertEquals(0, rowCount("SpeakerTurn"))
    }

    private suspend fun start(now: Long = 1): TranscriptionAttempt {
        val id = requireNotNull(repository.enqueue(recording.id, now))
        return requireNotNull(repository.start(id, now + 1))
    }

    private fun rowCount(table: String): Int =
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $table").use { row ->
            check(row.moveToFirst())
            row.getInt(0)
        }
}
