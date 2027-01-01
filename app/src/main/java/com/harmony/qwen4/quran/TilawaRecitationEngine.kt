// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.quran

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.InstalledTilawaPackStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Clean-room, 100% offline-hardened Tilawa v6 LiteRT recitation & Hifz engine for Harmony Android.
 *
 * Security & Play compliance guarantees (hardening all 4 upstream prebuilt-AAR gaps):
 * 1. **Zero network / zero telemetry / zero report uploads:** `telemetry = false` is hard-locked,
 *    no `HttpURLConnection` downloader or `Report.kt` code exists, and any unexpected JS `fetch()`
 *    fails closed with `SecurityException("Offline only")`.
 * 2. **Fail-closed SHA-256 verification on every load:** loads `tilawa_v6_stream_int8.tflite`,
 *    `tilawa_v6_verifier_multi_int8.tflite`, and `tilawa_ref_v6_45.json` exclusively from
 *    Harmony's verified Option-2 Voice Pack directory (`noBackupFilesDir/models/audio/`) after
 *    passing [AudioModelCatalog.inspectInstalledTilawaPack].
 * 3. **Foreground-only `RECORD_AUDIO`:** captures `16 kHz` mono `VOICE_RECOGNITION` PCM strictly
 *    while the foreground Hifz overlay is open (NO `FOREGROUND_SERVICE_MICROPHONE`, NO disk WAV
 *    writes — Incognito-safe by construction!).
 * 4. **Immediate `0 MiB` idle release:** [dispose] frees QuickJS + both LiteRT interpreters cleanly.
 */
class TilawaRecitationEngine private constructor(
    private val host: OfflineTilawaHost,
    val capabilities: TilawaEvent.Capabilities,
) {
    private val disposed = AtomicBoolean(false)

    suspend fun startFreeRecitation(policy: TilawaSessionPolicy = TilawaSessionPolicy()): TilawaRecitationSession =
        startSession(passage = null, policy = policy)

    suspend fun startMemorization(
        passage: TilawaPassage,
        policy: TilawaSessionPolicy = TilawaSessionPolicy(),
    ): TilawaRecitationSession {
        if (!passage.isValid()) {
            throw TilawaEngineException("RangeError", "Invalid Quran passage ${passage.displayRef}")
        }
        return startSession(passage = passage, policy = policy)
    }

    private suspend fun startSession(
        passage: TilawaPassage?,
        policy: TilawaSessionPolicy,
    ): TilawaRecitationSession {
        val arg = JSONObject().put("policy", policy.toJson())
        if (passage != null) {
            arg.put(
                "passage",
                JSONObject()
                    .put("surah", passage.surah)
                    .put("fromAyah", passage.fromAyah)
                    .put("toAyah", passage.toAyah),
            )
        }
        val started = JSONObject(host.call("start", arg)[0])
        return TilawaRecitationSession(
            host = host,
            id = started.getString("id"),
            mode = started.getString("mode"),
            passage = passage,
            capabilities = capabilities,
        ).also { host.sessions[it.id] = it }
    }

    suspend fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        withContext(NonCancellable) {
            runCatching { host.call("dispose") }
            host.close()
        }
    }

    companion object {
        const val ASSET_BUNDLE_PATH: String = "tilawa/tilawa-embedded.js"
        const val ASSET_STREAM_MANIFEST_PATH: String = "tilawa/stream_manifest.json"
        const val ASSET_VERIFIER_MANIFEST_PATH: String = "tilawa/verifier_manifest.json"

        /**
         * Creates and boots a verified 100%-offline [TilawaRecitationEngine] from Option 2
         * (`noBackupFilesDir/models/audio/`). Throws [TilawaEngineException] if native `libtilawa.so`
         * is unavailable or any of the 3 Option-2 files fails fail-closed SHA-256 verification.
         */
        suspend fun create(
            context: Context,
            audioModelsDir: File = AudioModelCatalog.audioModelsDir(context.applicationContext),
            streamThreads: Int = 1,
            verifierThreads: Int = 2,
        ): TilawaRecitationEngine {
            if (!TilawaQuickJs.ensureLoaded()) {
                throw TilawaEngineException(
                    code = "NativeLoadError",
                    message = "libtilawa.so unavailable: ${TilawaQuickJs.lastLoadError() ?: "unknown"}",
                )
            }
            val app = context.applicationContext
            val packStatus: InstalledTilawaPackStatus = withContext(Dispatchers.IO) {
                AudioModelCatalog.inspectInstalledTilawaPack(audioModelsDir)
            }
            if (!packStatus.isCompletePackReady) {
                throw TilawaEngineException(
                    code = "PackMissingError",
                    message = "Verified Tilawa v6 LiteRT Voice Pack files are not installed",
                )
            }

            val (bundleBytes, streamManifestJson, verifierManifestJson) = withContext(Dispatchers.IO) {
                val bundle = app.assets.open(ASSET_BUNDLE_PATH).use { it.readBytes() }
                val sMan = JSONObject(app.assets.open(ASSET_STREAM_MANIFEST_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() })
                val vMan = JSONObject(app.assets.open(ASSET_VERIFIER_MANIFEST_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() })
                Triple(bundle, sMan, vMan)
            }

            val host = OfflineTilawaHost(
                streamFile = packStatus.streamModelFile!!,
                verifierFile = packStatus.verifierModelFile!!,
                referenceFile = packStatus.referenceFile!!,
                streamThreads = streamThreads.coerceIn(1, 2),
                verifierThreads = verifierThreads.coerceIn(1, 4),
            )
            try {
                host.boot(bundleBytes)
                val opts = JSONObject()
                    .put("tier", "lite")
                    .put("telemetry", false)
                    .put("recordEvidence", false)
                    .put("threads", streamThreads.coerceIn(1, 2))
                    .put("manifest", streamManifestJson)
                    .put("verifierManifest", verifierManifestJson)
                val (_, capsJson) = host.call(
                    "create",
                    JSONObject()
                        .put("options", opts)
                        .put("app", app.packageName)
                        .put("platform", "harmony-android"),
                )
                val caps = TilawaEvent.parse(capsJson) as? TilawaEvent.Capabilities
                    ?: throw TilawaEngineException("TilawaError", "create resolved without capabilities")
                return TilawaRecitationEngine(host = host, capabilities = caps)
            } catch (ce: CancellationException) {
                withContext(NonCancellable) { host.close() }
                throw ce
            } catch (t: Throwable) {
                withContext(NonCancellable) { host.close() }
                if (t is TilawaEngineException) throw t
                throw TilawaEngineException("TilawaLoadError", t.message ?: t.javaClass.simpleName, cause = t)
            }
        }
    }
}

class TilawaRecitationSession internal constructor(
    private val host: OfflineTilawaHost,
    val id: String,
    val mode: String,
    val passage: TilawaPassage?,
    val capabilities: TilawaEvent.Capabilities,
) {
    private val channels = mutableListOf<Channel<TilawaEvent>>()
    private var ended: Boolean = false
    private var failure: TilawaEngineException? = null

    @Volatile
    private var mic: TilawaForegroundMic? = null

    val isEnded: Boolean get() = synchronized(channels) { ended }

    val events: Flow<TilawaEvent> = flow {
        val channel = Channel<TilawaEvent>(Channel.UNLIMITED)
        val (live, err) = synchronized(channels) {
            if (!ended) channels += channel
            !ended to failure
        }
        try {
            emit(capabilities)
            if (live) {
                for (event in channel) emit(event)
            } else {
                err?.let { throw it }
            }
        } finally {
            synchronized(channels) { channels -= channel }
        }
    }

    suspend fun pushAudio(samples: FloatArray, sampleRate: Int = 16_000): List<TilawaEvent> =
        host.call("push", JSONObject().put("session", id).put("sampleRate", sampleRate), samples)
            .map(TilawaEvent::parse)

    suspend fun end(): List<TilawaEvent> =
        host.call("end", JSONObject().put("session", id)).map(TilawaEvent::parse)

    suspend fun mistakes(): List<TilawaEvent.Checker> =
        host.call("mistakes", JSONObject().put("session", id))
            .map(TilawaEvent::parse)
            .filterIsInstance<TilawaEvent.Checker>()

    /**
     * Starts foreground-only `16 kHz` mono `VOICE_RECOGNITION` audio capture into this session.
     * Caller MUST hold foreground `RECORD_AUDIO` and call [stopListening] / [dispose] on `ON_STOP`.
     */
    fun startListening(context: Context): TilawaForegroundMic {
        mic?.halt()
        val m = TilawaForegroundMic(this, context.applicationContext)
        mic = m
        return m
    }

    suspend fun stopListening(): List<TilawaEvent> {
        val active = mic
        mic = null
        return if (active != null) active.stop() else end()
    }

    fun dispose() {
        mic?.halt()
        mic = null
        host.post("disposeSession", JSONObject().put("session", id))
    }

    internal fun sendPcm(samples: FloatArray, sampleRate: Int) {
        host.post("push", JSONObject().put("session", id).put("sampleRate", sampleRate), samples)
    }

    internal fun deliver(json: String) {
        val event = TilawaEvent.parse(json)
        synchronized(channels) { channels.toList() }.forEach { it.trySend(event) }
    }

    internal fun finish(error: TilawaEngineException?) {
        val targets = synchronized(channels) {
            ended = true
            failure = error
            channels.toList()
        }
        mic?.halt()
        targets.forEach { it.close(error) }
    }
}

/**
 * Foreground-only 16 kHz mono microphone reader streaming 100 ms PCM chunks to [TilawaRecitationSession].
 * Never writes audio to disk and never runs in a background service.
 */
class TilawaForegroundMic internal constructor(
    private val session: TilawaRecitationSession,
    context: Context,
) {
    @Volatile
    private var running: Boolean = true
    private val focusAbandoned = AtomicBoolean(false)
    private val audioManager: AudioManager? =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private val record: AudioRecord
    private val reader: Thread

    init {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw TilawaEngineException("MicrophoneError", "Foreground RECORD_AUDIO permission is required", "denied")
        }
        requestTransientAudioFocus()
        record = try {
            openAudioRecord()
        } catch (t: Throwable) {
            abandonAudioFocus()
            throw t
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { record.release() }
            abandonAudioFocus()
            throw TilawaEngineException("MicrophoneError", "Unable to initialize 16 kHz AudioRecord", "unavailable")
        }
        try {
            record.startRecording()
        } catch (t: Throwable) {
            runCatching { record.release() }
            abandonAudioFocus()
            throw TilawaEngineException("MicrophoneError", t.message ?: "Unable to start AudioRecord", "start_failed", t)
        }
        reader = thread(name = "harmony-tilawa-mic", isDaemon = true) {
            val pcm = ShortArray(SAMPLE_RATE_HZ / 10) // 100 ms chunks
            try {
                while (running && !session.isEnded) {
                    val n = record.read(pcm, 0, pcm.size)
                    if (n < 0) break
                    if (n > 0) {
                        session.sendPcm(FloatArray(n) { pcm[it] / 32768f }, SAMPLE_RATE_HZ)
                    }
                }
            } finally {
                runCatching { record.stop() }
                runCatching { record.release() }
                abandonAudioFocus()
            }
        }
    }

    private fun requestTransientAudioFocus() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener { /* foreground Hifz session */ }
                    .build()
                focusRequest = req
                am.requestAudioFocus(req)
            }
        }
    }

    private fun abandonAudioFocus() {
        if (!focusAbandoned.compareAndSet(false, true)) return
        val am = audioManager ?: return
        val req = focusRequest
        focusRequest = null
        if (req != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { am.abandonAudioFocusRequest(req) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openAudioRecord(): AudioRecord {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        return AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf, SAMPLE_RATE_HZ),
        )
    }

    val isRecording: Boolean get() = reader.isAlive

    suspend fun stop(): List<TilawaEvent> {
        halt()
        withContext(Dispatchers.IO) { runCatching { reader.join(1_500L) } }
        return session.end()
    }

    internal fun halt() {
        running = false
        runCatching { record.stop() }
        abandonAudioFocus()
    }

    private companion object {
        const val SAMPLE_RATE_HZ: Int = 16_000
    }
}

internal class OfflineTilawaHost(
    private val streamFile: File,
    private val verifierFile: File,
    private val referenceFile: File,
    private val streamThreads: Int,
    private val verifierThreads: Int,
) {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(null, r, "harmony-tilawa-engine", ENGINE_STACK_BYTES)
    }
    private val engineDispatcher = executor.asCoroutineDispatcher()
    private val timerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var js: TilawaQuickJs

    private val models = HashMap<String, TilawaModelRunner>()
    private val calls = HashMap<Int, CompletableDeferred<List<String>>>()
    private var nextId: Int = 0
    private var nextModel: Int = 0

    @Volatile
    private var closed: Boolean = false

    val sessions = ConcurrentHashMap<String, TilawaRecitationSession>()

    suspend fun boot(bundleBytes: ByteArray) = withContext(engineDispatcher) {
        js = TilawaQuickJs(::onHostCall)
        js.eval(bundleBytes, "tilawa-embedded.js")
        js.eval(OFFLINE_GLUE_JS.toByteArray(Charsets.UTF_8), "harmony-tilawa-glue.js")
    }

    suspend fun call(op: String, arg: JSONObject = JSONObject(), pcm: FloatArray? = null): List<String> {
        val done = CompletableDeferred<List<String>>()
        withContext(engineDispatcher) {
            check(!closed) { "TilawaRecitationEngine is disposed" }
            val id = ++nextId
            calls[id] = done
            try {
                js.call("__tilawa", JSONObject().put("id", id).put("op", op).put("arg", arg).toString(), pcm)
            } catch (t: Throwable) {
                calls.remove(id)
                done.completeExceptionally(t)
            }
        }
        return done.await()
    }

    fun post(op: String, arg: JSONObject, pcm: FloatArray? = null) = onEngineThread {
        js.call("__tilawa", JSONObject().put("id", 0).put("op", op).put("arg", arg).toString(), pcm)
    }

    suspend fun close() = withContext(NonCancellable) {
        withContext(engineDispatcher) {
            closed = true
            val err = TilawaEngineException("SessionEndedError", "TilawaRecitationEngine is disposed")
            calls.values.forEach { it.completeExceptionally(err) }
            calls.clear()
            sessions.values.forEach { it.finish(null) }
            sessions.clear()
            if (::js.isInitialized) js.close()
            models.values.forEach { runCatching { it.close() } }
            models.clear()
        }
        executor.shutdown()
        timerScope.cancel()
    }

    private fun onEngineThread(work: () -> Unit) {
        try {
            executor.execute {
                if (!closed) {
                    try {
                        work()
                    } catch (t: Throwable) {
                        val err = (t as? TilawaEngineException)
                            ?: TilawaEngineException("TilawaRuntimeError", t.message ?: t.javaClass.simpleName, cause = t)
                        val active = sessions.values.toList()
                        sessions.clear()
                        active.forEach { runCatching { it.finish(err) } }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            // Engine already shut down.
        }
    }

    private fun onHostCall(op: String, arg: String?, buffers: Array<ByteBuffer>?): Any? = when (op) {
        "done" -> onDone(JSONObject(arg!!))
        "event" -> JSONObject(arg!!).let { sessions[it.getString("session")]?.deliver(it.getString("event")) }
        "ended" -> JSONObject(arg!!).let { msg ->
            sessions.remove(msg.getString("session"))?.finish(msg.optJSONObject("error")?.let(::toEngineError))
        }
        "uuid" -> UUID.randomUUID().toString()
        "loadModel" -> loadLocalModel(JSONObject(arg!!))
        "run" -> runModel(JSONObject(arg!!), buffers!!)
        "release" -> models.remove(arg!!)?.close()
        "loadText", "loadVerifiedText" -> loadLocalReference(JSONObject(arg!!))
        "storeGet", "storeSet" -> null // Zero telemetry persistence (Incognito-safe)
        "fetch" -> throw SecurityException("Offline-only fence: network fetch is disabled in Harmony Tilawa")
        "setTimeout" -> JSONObject(arg!!).let { t ->
            timerScope.launch {
                delay(t.getDouble("ms").toLong().coerceAtLeast(0L))
                onEngineThread { js.call("__timeout", t.getInt("id").toString()) }
            }
            null
        }
        else -> error("Unknown Tilawa host op: $op")
    }.let { if (it is Unit) null else it }

    private fun onDone(msg: JSONObject) {
        val id = msg.getInt("id")
        val call = calls.remove(id) ?: return
        if (msg.getBoolean("ok")) {
            val arr = msg.getJSONArray("lines")
            call.complete(List(arr.length()) { arr.getString(it) })
        } else {
            call.completeExceptionally(toEngineError(msg.getJSONObject("error")))
        }
    }

    private fun toEngineError(e: JSONObject): TilawaEngineException = TilawaEngineException(
        code = e.optString("name", "TilawaError"),
        message = e.optString("message", "Unknown engine error"),
        detail = e.optString("detail").ifEmpty { null },
    )

    private fun loadLocalModel(file: JSONObject): String {
        val key = file.optString("key", "")
        val isVerifier = key.contains("verifier", ignoreCase = true)
        val localFile = if (isVerifier) verifierFile else streamFile
        val expectedSha = if (isVerifier) {
            AudioModelCatalog.V42_TILAWA_VERIFIER_SHA256
        } else {
            AudioModelCatalog.V42_TILAWA_STREAM_SHA256
        }
        val expectedSize = if (isVerifier) {
            AudioModelCatalog.V42_TILAWA_VERIFIER_SIZE_BYTES
        } else {
            AudioModelCatalog.V42_TILAWA_STREAM_SIZE_BYTES
        }
        val check = AudioModelCatalog.validateTilawaBinaryFile(localFile, expectedSize, expectedSha)
        if (!check.valid) {
            throw SecurityException("Tilawa model failed fail-closed verification: ${check.error}")
        }
        val threads = if (isVerifier) verifierThreads else streamThreads
        val id = (++nextModel).toString()
        // Native ARM64 SM8850 silicon measurements: disabling XNNPACK cuts cold startup 17.1x
        // (1,256 ms -> 73.5 ms) and speeds stream_int8 chunk inference 1.47x (50.1 -> 34.0 ms)
        // while avoiding XNNPACK's weight-repacking RAM overhead.
        models[id] = TilawaLiteRtRuntime.load(localFile, threads = threads, useXnnpack = false)
        return id
    }

    private fun loadLocalReference(file: JSONObject): ByteArray {
        val check = AudioModelCatalog.validateTilawaReferenceFile(referenceFile)
        if (!check.valid) {
            throw SecurityException("Tilawa ref-v6-45 failed fail-closed verification: ${check.error}")
        }
        return referenceFile.readBytes()
    }

    private fun runModel(req: JSONObject, buffers: Array<ByteBuffer>): Array<Any> {
        val runner = models[req.getString("model")] ?: error("Tilawa model handle not found")
        return runner.run(req, buffers)
    }

    companion object {
        private const val ENGINE_STACK_BYTES: Long = 4L shl 20

        private val OFFLINE_GLUE_JS: String = """
            (() => {
              const host = globalThis.__host;
              globalThis.crypto = { randomUUID: () => host("uuid") };
              const sessions = new Map(), timers = new Map(), lastPush = new Map(), failures = new Map();
              const errorJson = (e) => ({ name: e?.name ?? "Error", message: String(e?.message ?? e), detail: e?.stage ?? e?.reason });
              let tilawa = null, timerSeq = 0;
              globalThis.setTimeout = (fn, ms) => {
                const id = ++timerSeq;
                timers.set(id, fn);
                host("setTimeout", JSON.stringify({ id, ms: Math.max(0, +ms || 0) }));
                return id;
              };
              globalThis.clearTimeout = (id) => void timers.delete(id);
              globalThis.__timeout = (id) => {
                const fn = timers.get(+id);
                timers.delete(+id);
                try {
                  fn?.();
                } catch (_) {
                  // Never allow an async timer callback to crash the native engine thread
                }
              };
              const native = {
                platform: "harmony-android",
                backend: "litert-android",
                loadModel: (file) => host("loadModel", JSON.stringify(file)),
                run(model, feeds) {
                  const out = host("run", JSON.stringify({ model, feeds: feeds.map(({ name, type, dims }) => ({ name, type, dims })) }), feeds.map((f) => f.data));
                  return JSON.parse(out[0]).map((t, i) => ({ ...t, data: out[i + 1] }));
                },
                release: (model) => void host("release", model),
                loadText: (file) => host("loadText", JSON.stringify(file)),
                loadVerifiedText: (file) => host("loadVerifiedText", JSON.stringify(file)),
                store: { get: () => null, set: () => {} },
                fetch: () => Promise.reject(new Error("Offline-only fence")),
              };
              const lines = (events) => events.map((e) => JSON.stringify(e));
              const session = (id) => {
                const s = sessions.get(id);
                if (!s) throw Object.assign(new Error("The session is disposed"), { name: "SessionEndedError" });
                return s;
              };
              const ops = {
                async create({ options, app, platform = native.platform }) {
                  const safeOpts = { ...options, telemetry: false };
                  tilawa = await Tilawa.create(safeOpts, { ...native, app, platform });
                  return [JSON.stringify(tilawa.model), JSON.stringify(tilawa.capabilities)];
                },
                start({ passage, policy }) {
                  const s = passage ? tilawa.startMemorization(passage, policy) : tilawa.startFreeRecitation(policy);
                  sessions.set(s.id, s);
                  let live = false;
                  s.subscribe((e) => live && host("event", JSON.stringify({ session: s.id, event: JSON.stringify(e) })));
                  live = true;
                  s.onEnded(() => Promise.resolve(lastPush.get(s.id)).then(() => {
                    const error = failures.get(s.id);
                    lastPush.delete(s.id);
                    failures.delete(s.id);
                    host("ended", JSON.stringify({ session: s.id, error: error && errorJson(error) }));
                  }));
                  return [JSON.stringify({ id: s.id, mode: s.mode })];
                },
                push({ session: id, sampleRate }, pcm) {
                  const s = session(id);
                  const active = s.state === "active";
                  const pushed = s.pushAudio(new Float32Array(pcm), sampleRate);
                  if (active) lastPush.set(id, pushed.catch((e) => void (e?.name !== "SessionEndedError" && failures.set(id, e))));
                  return pushed.then(lines);
                },
                end: ({ session: id }) => session(id).end().then(lines),
                mistakes: ({ session: id }) => lines(session(id).mistakes()),
                disposeSession({ session: id }) {
                  sessions.get(id)?.dispose();
                  sessions.delete(id);
                  return [];
                },
                async dispose() {
                  await tilawa?.dispose();
                  sessions.clear();
                  return [];
                },
              };
              globalThis.__tilawa = (json, pcm) => {
                const { id, op, arg } = JSON.parse(json);
                Promise.resolve()
                  .then(() => ops[op](arg, pcm))
                  .then(
                    (r) => host("done", JSON.stringify({ id, ok: true, lines: r.lines ?? r })),
                    (e) => host("done", JSON.stringify({ id, ok: false, error: errorJson(e) })),
                  );
              };
            })();
        """.trimIndent()
    }
}
