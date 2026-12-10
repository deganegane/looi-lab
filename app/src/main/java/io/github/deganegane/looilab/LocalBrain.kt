package io.github.deganegane.looilab

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.AudioRecord
import android.media.MediaRecorder
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Where the model file stands: not there, coming down (0..1), or ready. */
data class ModelState(val ready: Boolean, val progress: Float?, val note: String)

/**
 * Stevo's brain on the phone itself: free, no quota, his thinking needs no internet.
 *   your voice → Android speech recognition → Gemma (LiteRT-LM) → Android text-to-speech.
 * The model has no tools; it steers face and body with tags at the start of its reply
 * ("[happy][nod] Naravno!"), which are acted on and never spoken.
 * The conversation is reported through [brain], so face, body language, memory and the rest
 * of the app do not care which brain is thinking.
 */
class LocalBrain(
    private val context: Context,
    private val brain: StevoBrain,
    private val face: FaceState,
    private val ble: LooiBle,
    private val memory: Memory,
    private val takePhoto: ((String?) -> Unit) -> Unit,
    /** One small JPEG of what the camera sees now, or null when the camera is off. */
    private val grabFrame: ((ByteArray?) -> Unit) -> Unit,
    private val onIdle: () -> Unit,
    private val onExpression: (Expr) -> Unit,
) {
    companion object {
        const val MODEL_NAME = "Gemma 4 E2B"
        const val MODEL_FILE = "gemma-4-E2B-it.litertlm"
        const val MODEL_URL = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/$MODEL_FILE?download=true"
        const val MODEL_SIZE_TEXT = "2,6 GB"
        private const val IDLE_MS = 45_000L
    }

    private val file = File(File(context.filesDir, "models").apply { mkdirs() }, MODEL_FILE)
    private val part = File(file.parentFile, "$MODEL_FILE.part")
    val modelReady: Boolean get() = file.exists() && file.length() > 100_000_000L

    private val _model = MutableStateFlow(ModelState(modelReady, null, ""))
    val model: StateFlow<ModelState> = _model.asStateFlow()

    // The engine and the conversation live on one thread of their own.
    private val llm = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + llm)
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private var engine: Engine? = null
    private var conversation: Conversation? = null
    private var thinking: Job? = null

    @Volatile var running = false
        private set
    @Volatile private var lastHeard = 0L
    private var errorsInRow = 0
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private val speaking = AtomicInteger(0)
    @Volatile private var generating = false

    // ------------------------------------------------------------------ Groq (big open models, free plan)
    // Whisper hears, a large open model (OpenAI's gpt-oss by default) thinks, the phone speaks.

    /** True while this conversation runs on Groq instead of a model on the phone. */
    @Volatile private var groq = false
    private val http by lazy { OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build() }
    private val GROQ = "https://api.groq.com/openai/v1"

    private fun level(pcm: ByteArray, n: Int): Float {
        var sum = 0.0; var c = 0; var i = 0
        while (i + 1 < n) { val v = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt(); sum += v.toDouble() * v; c++; i += 2 }
        return if (c == 0) 0f else (sqrt(sum / c) / 6000.0).toFloat().coerceIn(0f, 1f)
    }

    /** Records one thing you say: waits for a voice, stops after a pause. Null when stopped or asleep. */
    @SuppressLint("MissingPermission") // the microphone is asked for before any conversation starts
    private fun recordUtterance(): ByteArray? {
        val min = AudioRecord.getMinBufferSize(16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16_000, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 6_400) * 2)
        val frame = ByteArray(640) // 20 ms
        val before = ArrayDeque<ByteArray>() // a little of what came just before the voice
        val out = ByteArrayOutputStream()
        var voiced = false; var loud = 0; var quietMs = 0; var ms = 0
        val threshold = 0.04f
        try {
            rec.startRecording()
            while (running) {
                val n = rec.read(frame, 0, frame.size); if (n <= 0) continue
                val lv = level(frame, n); face.mic = lv
                if (!voiced) {
                    before.addLast(frame.copyOf(n)); if (before.size > 20) before.removeFirst()
                    loud = if (lv > threshold) loud + 1 else 0
                    if (loud >= 5) { voiced = true; for (b in before) out.write(b, 0, b.size); before.clear(); lastHeard = System.currentTimeMillis() }
                    else if (System.currentTimeMillis() - lastHeard > IDLE_MS) {
                        main.post { stop("· ${brain.name} je zaspao (tišina). Dodirni lice za novi razgovor."); onIdle() }
                        return null
                    }
                } else {
                    out.write(frame, 0, n); ms += 20
                    quietMs = if (lv < threshold * 0.6f) quietMs + 20 else 0
                    if (quietMs >= 900 || ms >= 25_000) break
                }
            }
        } finally {
            runCatching { rec.stop() }; rec.release(); face.mic = 0f
        }
        return if (voiced && running) out.toByteArray() else null
    }

    private fun wav(pcm: ByteArray): ByteArray {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000).putShort(2).putShort(16)
        h.put("data".toByteArray()).putInt(pcm.size)
        return h.array() + pcm
    }

    private fun groqError(code: Int, body: String): String = when (code) {
        401 -> "⚠ Groq ključ nije ispravan (Postavke → Mozak)."
        429 -> "⚠ Potrošena je Groq kvota. Probaj malo kasnije."
        else -> "⚠ Groq: $code ${runCatching { JSONObject(body).getJSONObject("error").getString("message") }.getOrDefault(body).take(120)}"
    }

    /** Speech → text with Whisper. Null on failure (the reason is logged). */
    private fun transcribe(pcm: ByteArray): String? {
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", "whisper-large-v3-turbo")
            .addFormDataPart("response_format", "json")
            .addFormDataPart("file", "audio.wav", wav(pcm).toRequestBody("audio/wav".toMediaType()))
        if (brain.language != "auto") form.addFormDataPart("language", brain.language)
        val req = Request.Builder().url("$GROQ/audio/transcriptions").header("Authorization", "Bearer ${brain.groqKey}").post(form.build()).build()
        return runCatching {
            http.newCall(req).execute().use { r ->
                val body = r.body?.string().orEmpty()
                if (!r.isSuccessful) { val why = groqError(r.code, body); main.post { stop(why) }; return null }
                JSONObject(body).optString("text").trim()
            }
        }.getOrElse { main.post { stop("⚠ Nema veze s Groqom: ${it.message?.take(80)}") }; null }
    }

    /** Whisper invents these out of silence and noise. */
    private val phantom = listOf("hvala što pratite", "hvala na gledanju", "thank you for watching", "thanks for watching", "titlovi", "untertitel", "subtitles")
    private fun isPhantom(t: String) = t.length < 2 || phantom.any { t.lowercase().contains(it) }

    private fun listenWhisper() {
        brain.publish(TalkState.LISTENING)
        io.launch {
            val pcm = recordUtterance() ?: return@launch
            brain.publish(TalkState.CONNECTING)
            val text = transcribe(pcm) ?: return@launch
            if (!running) return@launch
            if (isPhantom(text)) listen() else { lastHeard = System.currentTimeMillis(); answer(text) }
        }
    }

    /** The reply, streamed token by token. */
    private fun groqStream(text: String): Flow<String> = flow {
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", persona()))
        history.takeLast(16).forEach { (u, a) ->
            messages.put(JSONObject().put("role", "user").put("content", u)); messages.put(JSONObject().put("role", "assistant").put("content", a))
        }
        messages.put(JSONObject().put("role", "user").put("content", text))
        fun call(effort: Boolean) = http.newCall(Request.Builder().url("$GROQ/chat/completions")
            .header("Authorization", "Bearer ${brain.groqKey}")
            .post(JSONObject().put("model", brain.groqModel).put("messages", messages).put("stream", true).put("temperature", 0.8)
                .apply { if (effort) put("reasoning_effort", "low") }
                .toString().toRequestBody("application/json".toMediaType())).build()).execute()
        var r = call(true)
        if (r.code == 400) { r.close(); r = call(false) } // a model without a thinking dial
        r.use { resp ->
            if (!resp.isSuccessful) error(groqError(resp.code, resp.body?.string().orEmpty()))
            val src = resp.body!!.source()
            while (true) {
                val line = src.readUtf8Line() ?: break
                if (!line.startsWith("data:")) continue
                val data = line.substring(5).trim()
                if (data == "[DONE]") break
                val delta = runCatching { JSONObject(data).getJSONArray("choices").getJSONObject(0).getJSONObject("delta") }.getOrNull() ?: continue
                if (!delta.isNull("content")) emit(delta.getString("content"))
            }
        }
    }.flowOn(Dispatchers.IO)

    // ------------------------------------------------------------------ Ollama on the EVO-X2 (home)
    // The phone hears (speech recognition), a big model on the EVO-X2 thinks, the phone speaks.
    // When he is asked to look at something, a camera frame goes to the vision model.

    /** True while this conversation runs on the EVO-X2. */
    @Volatile private var ollama = false
    private val ollamaHttp by lazy {
        OkHttpClient.Builder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(180, TimeUnit.SECONDS).build()
    }
    private val quickHttp by lazy {
        OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).build()
    }

    /** "192.168.18.81" → "http://192.168.18.81:11434". */
    private fun ollamaBase(): String {
        var u = brain.ollamaUrl.trim().trimEnd('/')
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
        val host = u.substringAfter("://")
        if (!host.contains(':')) u = "$u:11434"
        return u
    }

    /** The models on the EVO-X2, or null when it does not answer. Blocks for a few seconds at most. */
    fun ollamaModels(): List<String>? = runCatching {
        quickHttp.newCall(Request.Builder().url("${ollamaBase()}/api/tags").build()).execute().use { r ->
            if (!r.isSuccessful) return null
            val arr = JSONObject(r.body?.string().orEmpty()).optJSONArray("models") ?: JSONArray()
            (0 until arr.length()).map { arr.getJSONObject(it).optString("name") }
        }
    }.getOrNull()

    /**
     * Is the chat model already in the EVO-X2's memory? A big one (qwen3.5:122b, 81 GB) takes about
     * two minutes to load from disk, so Stevo says so instead of standing there silent. Null: no answer.
     */
    fun ollamaLoaded(): Boolean? = runCatching {
        quickHttp.newCall(Request.Builder().url("${ollamaBase()}/api/ps").build()).execute().use { r ->
            if (!r.isSuccessful) return null
            val arr = JSONObject(r.body?.string().orEmpty()).optJSONArray("models") ?: JSONArray()
            val want = brain.ollamaModel
            (0 until arr.length()).any { arr.getJSONObject(it).optString("name").let { n -> n == want || n == "$want:latest" } }
        }
    }.getOrNull()

    /** Starts loading the chat model on the EVO-X2 and keeps it there, so the first answer is quick. Fire and forget. */
    fun ollamaWarm() {
        if (viaChat) { chatVoiceWarm(); return }
        io.launch {
            runCatching {
                val body = JSONObject().put("model", brain.ollamaModel).put("keep_alive", -1).toString().toRequestBody("application/json".toMediaType())
                ollamaHttp.newCall(Request.Builder().url("${ollamaBase()}/api/generate").post(body).build()).execute().close()
            }
        }
    }

    private val lookWords = listOf(
        "vidiš", "vidis", "vidi li", "vidi ovo", "pogledaj", "pogledati", "pogle", "što je ovo", "sto je ovo",
        "što držim", "sto drzim", "u ruci", "kako izgledam", "što nosim", "sto nosim", "koja je ovo", "koji je ovo",
        "can you see", "look at", "what is this", "what am i holding", "siehst du", "schau",
    )
    private fun wantsToSee(text: String) = text.lowercase().let { t -> lookWords.any { t.contains(it) } }

    private suspend fun frameNow(): ByteArray? = withTimeoutOrNull(2_500) {
        suspendCancellableCoroutine { c -> grabFrame { jpg -> if (c.isActive) c.resume(jpg) } }
    }

    /** The reply from the EVO-X2, streamed token by token. */
    private fun ollamaStream(text: String, image: ByteArray?): Flow<String> = flow {
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", persona()))
        history.takeLast(16).forEach { (u, a) ->
            messages.put(JSONObject().put("role", "user").put("content", u)); messages.put(JSONObject().put("role", "assistant").put("content", a))
        }
        val user = JSONObject().put("role", "user").put("content", text)
        if (image != null) user.put("images", JSONArray().put(Base64.encodeToString(image, Base64.NO_WRAP)))
        messages.put(user)
        val model = if (image != null) brain.ollamaVisionModel else brain.ollamaModel
        fun call(noThinking: Boolean) = ollamaHttp.newCall(Request.Builder().url("${ollamaBase()}/api/chat")
            .post(JSONObject().put("model", model).put("messages", messages).put("stream", true).put("keep_alive", if (image != null) "10m" as Any else -1) // -1 must be a number: "-1" is refused
                .put("options", JSONObject().put("temperature", 0.8))
                .apply { if (noThinking) put("think", false) }
                .toString().toRequestBody("application/json".toMediaType())).build()).execute()
        var r = call(true)
        if (r.code == 400) { r.close(); r = call(false) } // a model without a thinking switch
        r.use { resp ->
            if (!resp.isSuccessful) {
                val body = resp.body?.string().orEmpty()
                val why = runCatching { JSONObject(body).getString("error") }.getOrDefault(body).take(120)
                error(if (resp.code == 404) "⚠ EVO-X2 nema model $model (Postavke → Mozak)." else "⚠ EVO-X2: ${resp.code} $why")
            }
            val src = resp.body!!.source()
            while (true) {
                val line = src.readUtf8Line() ?: break
                if (line.isBlank()) continue
                val o = runCatching { JSONObject(line) }.getOrNull() ?: continue
                if (o.has("error")) error("⚠ EVO-X2: ${o.optString("error").take(120)}")
                val piece = o.optJSONObject("message")?.optString("content").orEmpty()
                if (piece.isNotEmpty()) emit(piece)
                if (o.optBoolean("done")) break
            }
        }
    }.flowOn(Dispatchers.IO)

    // ------------------------------------------------------------------ the EVO Chat server on the EVO-X2
    // The same server the EVO app talks to: whichever model is active there thinks, it searches the internet,
    // remembers and speaks. HTTPS with a password, so the phone needs no Tailscale.

    /** True when the EVO-X2 is reached through the EVO Chat server instead of Ollama. */
    val viaChat: Boolean get() = brain.evoVia == "chat"
    @Volatile private var evoJob: String? = null
    private val json = "application/json".toMediaType()

    private fun chatBase(): String {
        var u = brain.evoChatUrl.trim().trimEnd('/')
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
        return u
    }

    /** Signs in with the saved password and keeps the cookie. Null when it worked, otherwise why not. */
    private fun chatLogin(http: OkHttpClient): String? {
        if (brain.evoPassword.isBlank()) return "upiši lozinku za EVO (Postavke → Mozak)"
        return runCatching {
            http.newCall(Request.Builder().url("${chatBase()}/api/login")
                .post(JSONObject().put("password", brain.evoPassword).toString().toRequestBody(json)).build()).execute().use { r ->
                val cookie = r.headers("Set-Cookie").firstOrNull { it.startsWith("evo_token=") }?.substringBefore(';')
                when {
                    cookie != null -> { brain.evoCookie = cookie; null }
                    r.code == 401 || r.code == 403 -> "lozinka za EVO nije točna (Postavke → Mozak)"
                    r.code == 429 -> "previše pokušaja prijave, pričekaj 5 minuta"
                    r.isSuccessful -> null // a server without a password
                    else -> "prijava na EVO nije uspjela (${r.code})"
                }
            }
        }.getOrElse { "EVO se ne javlja" }
    }

    /** A request to the EVO Chat server; signs in (again) when the server asks for it. The caller closes the response. */
    private fun chatCall(http: OkHttpClient, make: () -> Request.Builder): okhttp3.Response {
        fun send() = http.newCall(make().apply { brain.evoCookie.takeIf { it.isNotBlank() }?.let { header("Cookie", it) } }.build()).execute()
        val r = send()
        if (r.code != 401) return r
        r.close()
        chatLogin(http)?.let { error("⚠ EVO: $it") }
        return send()
    }

    class EvoModel(val id: String, val name: String)
    class EvoState(val current: String, val status: String, val models: List<EvoModel>) {
        val currentName: String get() = models.firstOrNull { it.id == current }?.name ?: current
    }

    /** What the EVO Chat server is running, or the reason it cannot be asked. Blocks for a few seconds at most. */
    fun chatState(): Result<EvoState> = runCatching {
        chatCall(quickHttp) { Request.Builder().url("${chatBase()}/api/models") }.use { r ->
            if (!r.isSuccessful) error("⚠ EVO: ${r.code}")
            val o = JSONObject(r.body?.string().orEmpty())
            val arr = o.optJSONArray("models") ?: JSONArray()
            EvoState(o.optString("current"), o.optString("status"),
                (0 until arr.length()).map { arr.getJSONObject(it).let { m -> EvoModel(m.optString("id"), m.optString("name")) } })
        }
    }

    /** Asks the EVO Chat server to load another model. */
    fun chatSwitch(id: String): Boolean = runCatching {
        chatCall(quickHttp) { Request.Builder().url("${chatBase()}/api/switch").post(JSONObject().put("id", id).toString().toRequestBody(json)) }.use { it.isSuccessful }
    }.getOrDefault(false)

    /** Is the EVO-X2 there, by whichever way is chosen? [cold]: the model is still loading. [why]: set when it cannot be used. */
    class EvoCheck(val ok: Boolean, val cold: Boolean, val model: String, val why: String = "")
    fun evoCheck(): EvoCheck {
        if (!viaChat) {
            val models = ollamaModels() ?: return EvoCheck(false, false, brain.ollamaModel)
            return EvoCheck(true, ollamaLoaded() == false, brain.ollamaModel)
        }
        val st = chatState().getOrElse { return EvoCheck(false, false, "", it.message.orEmpty().takeIf { m -> m.startsWith("⚠") }.orEmpty()) }
        return EvoCheck(true, st.status == "loading", st.currentName)
    }

    /** The reply from the EVO Chat server, streamed token by token. [web]: let it look things up on the internet. */
    private fun chatStream(text: String, image: ByteArray?, web: Boolean): Flow<String> = flow {
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", persona()))
        history.takeLast(16).forEach { (u, a) ->
            messages.put(JSONObject().put("role", "user").put("content", u)); messages.put(JSONObject().put("role", "assistant").put("content", a))
        }
        messages.put(JSONObject().put("role", "user").put("content",
            if (image == null) text else JSONArray()
                .put(JSONObject().put("type", "text").put("text", text))
                .put(JSONObject().put("type", "image_url").put("image_url",
                    JSONObject().put("url", "data:image/jpeg;base64," + Base64.encodeToString(image, Base64.NO_WRAP))))))
        val body = JSONObject().put("messages", messages).put("stream", true).put("temperature", 0.7)
            .put("web", web).put("agent", false).put("memory", brain.evoMemory)
        if (!brain.evoThink) body.put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
        val id = chatCall(ollamaHttp) { Request.Builder().url("${chatBase()}/api/gen").post(body.toString().toRequestBody(json)) }.use { r ->
            val txt = r.body?.string().orEmpty()
            if (!r.isSuccessful) error("⚠ EVO: " + (runCatching { JSONObject(txt).getJSONObject("error").getString("message") }.getOrDefault("${r.code}")).take(120))
            JSONObject(txt).getString("id")
        }
        evoJob = id
        try {
            chatCall(ollamaHttp) { Request.Builder().url("${chatBase()}/api/gen/$id?from=0") }.use { r ->
                if (!r.isSuccessful) error("⚠ EVO: ${r.code}")
                val src = r.body!!.source()
                while (true) {
                    val line = src.readUtf8Line() ?: break
                    if (line.startsWith("event: end")) break
                    if (!line.startsWith("data:")) continue
                    val o = runCatching { JSONObject(line.substring(5).trim()) }.getOrNull() ?: continue
                    o.optJSONObject("error")?.let { error("⚠ EVO: ${it.optString("message").take(120)}") }
                    if (o.has("evo_tool")) brain.log("🔧 ${o.opt("evo_tool").toString().take(80)}")
                    val piece = o.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")?.optString("content", "").orEmpty()
                    if (piece.isNotEmpty() && piece != "null") emit(piece)
                }
            }
        } finally { evoJob = null }
    }.flowOn(Dispatchers.IO)

    /** Tells the server to stop a reply nobody is listening to any more. */
    private fun chatStopJob() {
        val id = evoJob ?: return
        evoJob = null
        io.launch { runCatching { chatCall(quickHttp) { Request.Builder().url("${chatBase()}/api/gen/$id/stop").post("{}".toRequestBody(json)) }.close() } }
    }

    /** The voice service on the EVO-X2 starts on demand and takes about half a minute; until then the phone speaks. */
    @Volatile private var chatVoiceReady = false
    private var chatVoiceWarming: Job? = null
    fun chatVoiceWarm() {
        if (!viaChat || !brain.evoVoice || chatVoiceReady || chatVoiceWarming?.isActive == true) return
        chatVoiceWarming = io.launch {
            repeat(30) {
                val ready = runCatching {
                    chatCall(quickHttp) { Request.Builder().url("${chatBase()}/api/tts/warm") }.use { r -> r.isSuccessful && JSONObject(r.body?.string().orEmpty()).optBoolean("ready") }
                }.getOrDefault(false)
                if (ready) { chatVoiceReady = true; evoVoiceOff = false; return@launch }
                delay(3_000)
            }
        }
    }

    // ------------------------------------------------------------------ Gemini Nano (built into the phone)

    /** True: Gemini Nano through ML Kit; false: Gemma through LiteRT-LM. */
    private val nanoMode: Boolean get() = brain.localModel == "nano"
    private val nano by lazy { Generation.getClient() }
    @Volatile private var nanoOk = false
    private val _nano = MutableStateFlow("")
    /** What the phone says about Gemini Nano, for the settings page. */
    val nanoState: StateFlow<String> = _nano.asStateFlow()
    private val history = ArrayList<Pair<String, String>>()

    /** The chosen on-device model can be used right now. */
    val ready: Boolean get() = if (nanoMode) nanoOk else modelReady

    fun refreshNano(download: Boolean = false) {
        io.launch {
            runCatching {
                when (nano.checkStatus()) {
                    FeatureStatus.AVAILABLE -> { nanoOk = true; _nano.value = "✓ Gemini Nano je spreman na ovom mobitelu." }
                    FeatureStatus.DOWNLOADING -> { nanoOk = false; _nano.value = "Mobitel upravo preuzima Gemini Nano, probaj malo kasnije." }
                    FeatureStatus.DOWNLOADABLE -> {
                        nanoOk = false
                        if (!download) _nano.value = "Gemini Nano se može preuzeti na ovaj mobitel."
                        else nano.download().collect { st ->
                            when (st) {
                                is DownloadStatus.DownloadProgress -> _nano.value = "Preuzimam… %.0f MB".format(st.totalBytesDownloaded / 1e6)
                                is DownloadStatus.DownloadFailed -> _nano.value = "Preuzimanje nije uspjelo: ${st.e.message}"
                                DownloadStatus.DownloadCompleted -> { nanoOk = true; _nano.value = "✓ Gemini Nano je spreman na ovom mobitelu." }
                                else -> _nano.value = "Preuzimam Gemini Nano…"
                            }
                        }
                    }
                    else -> { nanoOk = false; _nano.value = "Gemini Nano nije dostupan na ovom mobitelu (ili AICore još nije spreman)." }
                }
            }.onFailure { nanoOk = false; _nano.value = "Gemini Nano: ${it.message ?: it.javaClass.simpleName}" }
        }
    }

    init { refreshNano() }

    private fun nanoPrompt(text: String): String = buildString {
        append(persona())
        if (history.isNotEmpty()) {
            append("\n\nThe conversation so far:\n")
            history.takeLast(6).forEach { (u, a) -> append("Person: ").append(u).append('\n').append("You: ").append(a).append('\n') }
        }
        append("\nPerson: ").append(text).append("\nYou:")
    }

    // ------------------------------------------------------------------ the model file

    private var download: Job? = null

    fun downloadModel() {
        if (download?.isActive == true || modelReady) return
        download = io.launch {
            val http = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
            try {
                var have = if (part.exists()) part.length() else 0L
                val req = Request.Builder().url(MODEL_URL).apply { if (have > 0) header("Range", "bytes=$have-") }.build()
                http.newCall(req).execute().use { r ->
                    if (r.code == 401 || r.code == 403) error("Hugging Face traži prijavu za ovaj model. Preuzmi datoteku ručno pa je učitaj gumbom ispod.")
                    if (!r.isSuccessful) error("HTTP ${r.code}")
                    if (r.code != 206) have = 0
                    val total = have + (r.body?.contentLength() ?: -1L)
                    RandomAccessFile(part, "rw").use { out ->
                        out.seek(have)
                        val buf = ByteArray(1 shl 16)
                        val src = r.body!!.byteStream()
                        var lastShown = 0L
                        while (isActive) {
                            val n = src.read(buf); if (n < 0) break
                            out.write(buf, 0, n); have += n
                            if (have - lastShown > 8_000_000) {
                                lastShown = have
                                _model.value = ModelState(false, if (total > 0) have / total.toFloat() else 0f,
                                    "%.0f MB".format(have / 1e6) + if (total > 0) " / %.0f MB".format(total / 1e6) else "")
                            }
                        }
                        if (total > 0 && have < total) error("preuzimanje prekinuto, nastavi ga ponovno")
                    }
                }
                part.renameTo(file)
                _model.value = ModelState(true, null, "Model je spreman.")
            } catch (t: Throwable) {
                _model.value = ModelState(false, null, "Nije uspjelo: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    fun cancelDownload() { download?.cancel(); _model.value = ModelState(modelReady, null, "Preuzimanje zaustavljeno; nastavlja se odakle je stalo.") }

    /** A model file picked by hand (downloaded in a browser, or a fine-tuned one). */
    fun importModel(uri: Uri) {
        io.launch {
            _model.value = ModelState(false, 0f, "Kopiram datoteku…")
            runCatching {
                context.contentResolver.openInputStream(uri)!!.use { src -> part.outputStream().use { src.copyTo(it, 1 shl 16) } }
                release(); file.delete(); part.renameTo(file)
            }.onSuccess { _model.value = ModelState(modelReady, null, if (modelReady) "Model je učitan." else "Datoteka ne izgleda kao model.") }
                .onFailure { _model.value = ModelState(modelReady, null, "Nije uspjelo: ${it.message}") }
        }
    }

    fun deleteModel() {
        release(); file.delete(); part.delete()
        _model.value = ModelState(false, null, "")
    }

    // ------------------------------------------------------------------ conversation

    private fun languageTag() = when (brain.language) { "hr" -> "hr-HR"; "en" -> "en-US"; "de" -> "de-DE"; else -> Locale.getDefault().toLanguageTag() }
    private fun languageName() = when (brain.language) { "hr" -> "Croatian"; "en" -> "English"; "de" -> "German"; else -> "the language the person speaks" }

    private fun persona(): String = """
        You are ${brain.name}, a small desk robot with two glowing orange eyes. You talk by voice with your owner.
        Personality: ${brain.personality.ifBlank { StevoBrain.DEFAULT_PERSONALITY }}
        Always answer in ${languageName()}. One or two short spoken sentences, like a friend. No lists, no emojis, no markdown.
        ${if (brain.swearing) "Rude, cheeky language is fine with your owner, never hateful." else "Keep your language clean."}

        Begin EVERY answer with one feeling tag in square brackets, one of:
        ${Expr.entries.joinToString(" ") { "[${it.name.lowercase()}]" }}
        You may add one body tag after it: ${Gestures.all.keys.joinToString(" ") { "[$it]" }}
        Other tags you can use when it fits: [photo] takes a photo, [light_on] and [light_off] switch your lamp,
        [remember: one short fact] saves something important about the person (their name first of all).
        Tags are acted on and never spoken. Example: [happy][nod] Naravno, baš sam dobro!
    """.trimIndent() + (if (!brain.canSearch && !(ollama && viaChat)) "" else """

        You can look things up on the internet. When the answer needs anything current or something you are not sure of
        (weather, news, sports results, prices, opening hours, dates of events, facts about people or places), answer ONLY
        with a feeling tag, a few words like "Čekaj, da provjerim." and the tag [search: short search query in the best language for it].
        Then stop. You will get the results and answer properly. Never invent current facts.
    """.trimIndent()) + "\n\n" + memory.promptSection(tools = false)

    fun start(useGroq: Boolean = false, useOllama: Boolean = false) {
        if (running) return
        groq = useGroq && !useOllama
        ollama = useOllama
        if (groq && brain.groqKey.isBlank()) { brain.log("⚠ Upiši Groq ključ (Postavke → Mozak)."); face.say("Upiši Groq ključ u Postavkama"); return }
        if (!groq && !ollama && !ready) { brain.log("⚠ Model na mobitelu nije spreman (Postavke → Mozak)."); face.say("Model na mobitelu nije spreman"); return }
        running = true; errorsInRow = 0; lastHeard = System.currentTimeMillis(); evoVoiceOff = false
        history.clear()
        brain.beginExternal()
        if (viaChat) chatVoiceWarm()
        brain.log(if (ollama && viaChat) "· ${brain.name} razmišlja na EVO-X2 (EVO Chat: model, internet, pamćenje i glas s EVO-a)"
            else if (ollama) "· ${brain.name} razmišlja na EVO-X2 (${brain.ollamaModel}, za gledanje ${brain.ollamaVisionModel})"
            else if (groq) "· ${brain.name} razmišlja preko Groqa (${brain.groqModel})" else "· ${brain.name} razmišlja na mobitelu (${if (nanoMode) "Gemini Nano" else MODEL_NAME})")
        if (tts == null) tts = TextToSpeech(context) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) = spoken()
                @Deprecated("old API") override fun onError(id: String?) = spoken()
            })
        }
        if (groq || ollama || nanoMode) { listen(); return }
        scope.launch {
            if (engine == null) face.say("Učitavam model…")
            if (!ensureEngine()) { stop("⚠ Model se nije učitao. Probaj ga ponovno preuzeti."); return@launch }
            runCatching { conversation?.close() }
            conversation = runCatching {
                engine!!.createConversation(ConversationConfig(
                    systemInstruction = Contents.of(persona()),
                    samplerConfig = SamplerConfig(topK = 40, topP = 0.95, temperature = 0.8),
                ))
            }.getOrElse { stop("⚠ Model: ${it.message}"); return@launch }
            listen()
        }
    }

    private fun ensureEngine(): Boolean {
        if (engine != null) return true
        for (gpu in listOf(true, false)) {
            try {
                val e = Engine(EngineConfig(modelPath = file.absolutePath, backend = if (gpu) Backend.GPU() else Backend.CPU(), cacheDir = context.cacheDir.path))
                e.initialize()
                engine = e
                brain.log("· model učitan (${if (gpu) "GPU" else "CPU"})")
                return true
            } catch (t: Throwable) {
                brain.log("· ${if (gpu) "GPU" else "CPU"} ne ide: ${t.message?.take(80)}")
            }
        }
        return false
    }

    /** Frees the model's memory. */
    fun release() {
        scope.launch {
            runCatching { conversation?.close() }; conversation = null
            runCatching { engine?.close() }; engine = null
        }
    }

    fun stop(reason: String) {
        if (!running) return
        running = false
        main.post { runCatching { recognizer?.cancel(); recognizer?.destroy() }; recognizer = null }
        runCatching { tts?.stop() }; stopEvoVoice(); chatStopJob(); speaking.set(0); generating = false
        main.postDelayed({ hush(false) }, 400) // after the recognizer's last chime
        val job = thinking
        if (groq || ollama || nanoMode) job?.cancel()
        scope.launch {
            // Stop a reply that is still being written, then drop the conversation; the engine stays loaded.
            var tries = 0
            while (job?.isActive == true && tries++ < 30) { runCatching { conversation?.cancelProcess() }; delay(100) }
            runCatching { conversation?.close() }; conversation = null
        }
        brain.stop(reason)
    }

    // ---- listening

    // Android's speech recognition plays a chime every time it starts and stops listening, and it
    // restarts every few seconds while nobody speaks. Those chimes are silenced while he listens;
    // the sound comes back before he speaks and when the conversation ends.
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
    private var hushed = false
    private fun hush(on: Boolean) {
        if (hushed == on) return
        hushed = on
        val how = if (on) android.media.AudioManager.ADJUST_MUTE else android.media.AudioManager.ADJUST_UNMUTE
        for (stream in intArrayOf(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.STREAM_NOTIFICATION, android.media.AudioManager.STREAM_SYSTEM))
            runCatching { audio.adjustStreamVolume(stream, how, 0) }
    }

    private fun listen() = main.post {
        if (!running) return@post
        if (groq) { listenWhisper(); return@post }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) { stop("⚠ Na mobitelu nema prepoznavanja govora."); return@post }
        brain.publish(TalkState.LISTENING)
        hush(true)
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(context).also { recognizer = it; it.setRecognitionListener(listener) }
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag())
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true))
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() { lastHeard = System.currentTimeMillis() }
        override fun onRmsChanged(rmsdB: Float) { face.mic = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f) }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() { face.mic = 0f }
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onResults(results: Bundle?) {
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            errorsInRow = 0
            if (text.isEmpty()) relisten() else { lastHeard = System.currentTimeMillis(); answer(text) }
        }

        override fun onError(error: Int) {
            if (!running) return
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> relisten()
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> main.postDelayed({ relisten() }, 500)
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> stop("⚠ Nema dozvole za mikrofon.")
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER ->
                    stop("⚠ Prepoznavanje govora treba internet (ili preuzmi hrvatski za govor bez mreže u postavkama mobitela).")
                else -> if (++errorsInRow > 5) stop("⚠ Prepoznavanje govora ne radi (greška $error).") else main.postDelayed({ relisten() }, 400)
            }
        }
    }

    private fun relisten() {
        if (!running) return
        if (System.currentTimeMillis() - lastHeard > IDLE_MS) {
            stop("· ${brain.name} je zaspao (tišina). Dodirni lice za novi razgovor."); onIdle()
        } else listen()
    }

    // ---- thinking and speaking

    private val tagRe = Regex("\\[([^\\]]{1,120})]")

    /** Set by a [search: …] tag while a reply is being written. */
    @Volatile private var pendingSearch: String? = null

    /**
     * [text] is what the person said. [followUp], when set, is what the model gets instead:
     * the search results with the question again.
     */
    private fun answer(text: String, followUp: String? = null) {
        if (followUp == null) brain.log("ti: $text")
        pendingSearch = null
        brain.publish(TalkState.CONNECTING) // the little dot: he is thinking
        face.flash(Expr.THINKING); onExpression(Expr.THINKING)
        generating = true
        thinking = scope.launch {
            val all = StringBuilder(); var consumed = 0; val said = StringBuilder()
            fun flush(final: Boolean) {
                val pending = all.substring(consumed)
                var cut = if (final) pending.length - 1 else pending.indexOfLast { it == '.' || it == '!' || it == '?' || it == '\n' }
                // Never cut inside a tag that is still open.
                if (!final && cut >= 0 && pending.lastIndexOf('[', cut) > pending.lastIndexOf(']', cut)) cut = -1
                if (cut < 0) return
                val piece = pending.substring(0, cut + 1); consumed += cut + 1
                tagRe.findAll(piece).forEach { act(it.groupValues[1].trim()) }
                val speech = piece.replace(tagRe, " ").replace(Regex("[*_#`]"), "").replace(Regex("\\s+"), " ").trim()
                if (speech.isNotEmpty()) { said.append(speech).append(' '); say(speech) }
            }
            runCatching {
                var image: ByteArray? = null
                if (ollama && followUp == null && wantsToSee(text)) {
                    image = frameNow()
                    if (image != null) { face.flash(Expr.CURIOUS); brain.log(if (viaChat) "👁 gleda" else "👁 gleda (${brain.ollamaVisionModel})") }
                    else brain.log("· kamera nije upaljena (Postavke → Kamera: \"Stevo vidi\" ili praćenje lica)")
                }
                val input = followUp ?: text
                val chunks: Flow<String> =
                    if (ollama && viaChat) chatStream(input, image, web = followUp != null)
                    else if (ollama) ollamaStream(input, image)
                    else if (groq) groqStream(input)
                    else if (nanoMode) nano.generateContentStream(nanoPrompt(input)).map { it.candidates.firstOrNull()?.text ?: "" }
                    else conversation!!.sendMessageAsync(input).map { it.toString() }
                chunks.collect { chunk ->
                    // Some versions send the whole text so far, others only what is new.
                    if (all.isNotEmpty() && chunk.startsWith(all)) { all.setLength(0); all.append(chunk) } else all.append(chunk)
                    if (running) flush(false)
                }
            }.onFailure {
                if (running) {
                    val why = it.message.orEmpty()
                    if (groq && why.startsWith("⚠")) { generating = false; main.post { stop(why) }; return@launch }
                    if (ollama) {
                        generating = false
                        val msg = if (why.startsWith("⚠")) why else if (viaChat) "⚠ EVO-X2 se ne javlja (${why.take(60)}). Je li upaljen?" else "⚠ EVO-X2 se ne javlja (${why.take(60)}). Je li upaljen i je li Tailscale uključen na mobitelu?"
                        main.post { stop(msg) }; return@launch
                    }
                    brain.log("⚠ Model: ${why.take(100)}")
                }
            }
            if (running) flush(true)
            val query = pendingSearch?.takeIf { followUp == null }
            pendingSearch = null
            if (query != null && running) {
                brain.log("🔎 $query")
                face.flash(Expr.CURIOUS); onExpression(Expr.CURIOUS)
                if (ollama && viaChat) {
                    answer(text, "Look this up on the internet now: \"$query\". Then answer what I asked: \"$text\". " +
                        "Speak naturally, in one to three short sentences, no links, no [search] tag.")
                    return@launch
                }
                val found = withContext(Dispatchers.IO) { Search.run(brain, query) }
                if (!running) { generating = false; return@launch }
                val next = if (found.text != null)
                    "Search results for \"$query\" (${found.source}):\n${found.text}\n\n" +
                        "Using these results, answer what I asked: \"$text\". Speak naturally, in one to three short sentences, no links, no [search] tag."
                else "The internet search did not work (${found.source}). Tell me briefly that you could not check it right now, and answer \"$text\" only if you know it for sure. No [search] tag."
                if (found.text == null) brain.log("· pretraga nije uspjela: ${found.source}")
                answer(text, next)
                return@launch
            }
            generating = false
            if (said.isNotBlank()) { brain.log("${brain.name}: ${said.toString().trim()}"); history += text to said.toString().trim() }
            if (running && speaking.get() == 0) listen()
        }
    }

    private fun act(tag: String) {
        val t = tag.lowercase()
        val expr = Expr.entries.firstOrNull { it.name.lowercase() == t }
        when {
            expr != null -> { face.set(expr); onExpression(expr) }
            t in Gestures.all -> Gestures.perform(ble, t)
            t == "photo" -> { face.flash(Expr.SURPRISED); takePhoto { f -> if (f != null) { brain.log("📷 $f"); face.say("Slika spremljena") } } }
            t == "light_on" -> ble.launch { setLight(true) }
            t == "light_off" -> ble.launch { setLight(false) }
            t.startsWith("search") -> tag.substringAfter(':', "").trim().takeIf { it.length > 1 && brain.canSearch }?.let { pendingSearch = it }
            t.startsWith("remember") -> tag.substringAfter(':', "").trim().takeIf { it.length > 2 }?.let {
                if (memory.remember(it) == "saved") brain.log("🧠 $it")
            }
        }
    }

    private fun say(text: String) {
        val evo = useEvoVoice
        val t = tts
        if (!evo && (t == null || !ttsReady)) return
        if (speaking.getAndIncrement() == 0) {
            hush(false)
            brain.publish(TalkState.SPEAKING)
            if (t != null && ttsReady) {
                runCatching { t.setLanguage(Locale.forLanguageTag(languageTag())) }
                t.setSpeechRate(brain.speed); t.setPitch(brain.pitch)
            }
            // No sound level from the voice, so the eyes pulse to a made-up rhythm.
            io.launch { while (speaking.get() > 0 && running) { face.talk = 0.25f + Random.nextFloat() * 0.5f; delay(90) }; face.talk = 0f }
        }
        if (evo) {
            // Sentences are made on the EVO-X2 while the one before is still playing, and played in order.
            ensurePlayer()
            voiceQueue.trySend(text to io.async { fetchVoice(text) })
        } else t!!.speak(text, TextToSpeech.QUEUE_ADD, null, "s${System.nanoTime()}")
    }

    /** One sentence with the phone's voice, for a sentence already counted in [speaking]. */
    private fun sayOnPhone(text: String) {
        val t = tts
        if (t == null || !ttsReady) { spoken(); return }
        runCatching { t.setLanguage(Locale.forLanguageTag(languageTag())) }
        t.setSpeechRate(brain.speed); t.setPitch(brain.pitch)
        t.speak(text, TextToSpeech.QUEUE_ADD, null, "s${System.nanoTime()}")
    }

    // ------------------------------------------------------------------ the voice on the EVO-X2 (OmniVoice)

    /** Set when the EVO-X2 voice failed in this conversation: the phone speaks until the next one. */
    @Volatile private var evoVoiceOff = false
    private val useEvoVoice: Boolean get() = brain.evoVoice && !evoVoiceOff && (if (viaChat) chatVoiceReady else brain.voiceUrl.isNotBlank())
    private var voiceQueue = Channel<Pair<String, Deferred<ByteArray?>>>(Channel.UNLIMITED)
    private var player: Job? = null
    @Volatile private var track: AudioTrack? = null
    // A voice that comes later than this is worse than the phone's voice: he would just stand there silent.
    private val voiceHttp by lazy { OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).callTimeout(10, TimeUnit.SECONDS).build() }
    /** The test button may wait longer, to show how slow the voice really is. */
    private val voiceTestHttp by lazy { OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build() }

    private fun voiceBase(): String {
        var u = brain.voiceUrl.trim().trimEnd('/')
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
        if (!u.substringAfter("://").contains(':')) u = "$u:8002"
        return u
    }

    /** The sentence as a WAV from the EVO-X2, or null. Blocks. */
    private fun fetchVoice(text: String, http: OkHttpClient = voiceHttp): ByteArray? = runCatching {
        val body = JSONObject().put("text", text).put("speed", brain.speed.toDouble()).toString().toRequestBody("application/json".toMediaType())
        (if (viaChat) chatCall(http) { Request.Builder().url("${chatBase()}/api/tts").post(body) }
        else http.newCall(Request.Builder().url("${voiceBase()}/tts").post(body).build()).execute()).use { r ->
            if (r.isSuccessful) r.body?.bytes() else null
        }
    }.getOrNull()

    private fun ensurePlayer() {
        if (player?.isActive == true) return
        val queue = voiceQueue
        player = io.launch {
            for ((text, wav) in queue) {
                val bytes = wav.await()
                if (!running) { spoken(); continue }
                if (bytes == null) {
                    if (!evoVoiceOff) brain.log("· glas s EVO-X2 ne odgovara, govorim glasom mobitela")
                    evoVoiceOff = true
                    if (viaChat) { chatVoiceReady = false; chatVoiceWarm() } // it may have been switched off; start it again for later
                    sayOnPhone(text)
                    continue
                }
                playWav(bytes) { running }
                spoken()
            }
        }
    }

    private fun stopEvoVoice() {
        voiceQueue.cancel(); voiceQueue = Channel(Channel.UNLIMITED)
        player?.cancel(); player = null
        track?.let { runCatching { it.pause(); it.flush() } }
    }

    /** Plays a PCM16 WAV to the end (or until [keepGoing] turns false). Blocks. */
    private fun playWav(wav: ByteArray, keepGoing: () -> Boolean) {
        val bb = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        var rate = 24_000; var channels = 1; var pos = 12; var dataOff = -1; var dataLen = 0
        while (pos + 8 <= wav.size) {
            val id = String(wav, pos, 4, Charsets.US_ASCII); val len = bb.getInt(pos + 4)
            if (id == "fmt ") { channels = bb.getShort(pos + 10).toInt(); rate = bb.getInt(pos + 12) }
            if (id == "data") { dataOff = pos + 8; dataLen = minOf(len, wav.size - dataOff); break }
            pos += 8 + len + (len and 1)
        }
        if (dataOff < 0 || dataLen <= 0) return
        val mask = if (channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val at = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(maxOf(min, 16_384)).setTransferMode(AudioTrack.MODE_STREAM).build()
        track = at
        try {
            at.play()
            var off = dataOff; val end = dataOff + dataLen
            while (off < end && keepGoing()) { val n = at.write(wav, off, minOf(16_384, end - off)); if (n <= 0) break; off += n }
            val frames = dataLen / (2 * channels)
            val deadline = System.currentTimeMillis() + 4_000
            while (keepGoing() && at.playbackHeadPosition < frames && System.currentTimeMillis() < deadline) Thread.sleep(20)
        } finally {
            runCatching { at.stop() }; at.release(); if (track === at) track = null
        }
    }

    /** For the settings page: says a test sentence with the EVO-X2 voice. */
    fun testEvoVoice(done: (String) -> Unit) {
        io.launch {
            if (viaChat && !chatVoiceReady) {
                main.post { done("Palim glas na EVO-X2 (do minute)…") }
                chatVoiceWarm()
                var waited = 0
                while (!chatVoiceReady && waited++ < 90) delay(1_000)
                if (!chatVoiceReady) { main.post { done("✗ Glas na EVO-X2 se nije upalio. Je li EVO upaljen i lozinka točna?") }; return@launch }
            }
            val t0 = System.currentTimeMillis()
            val wav = fetchVoice("Bok! Ja sam ${brain.name}. Ovako zvučim s tvog EVO-X2.", voiceTestHttp)
            val took = (System.currentTimeMillis() - t0) / 1000.0
            if (wav == null) { main.post { done((if (viaChat) "✗ Glas s EVO-X2 se ne javlja nakon %.0f s." else "✗ Glas s EVO-X2 se ne javlja (${voiceBase()}) nakon %.0f s. Radi li stevo-voice i je li otvoren port 8002?").format(took)) }; return@launch }
            main.post {
                done("✓ Radi. Rečenica gotova za %.1f s.".format(took) +
                    if (took > 6) " To je presporo za razgovor (Stevo čeka najviše 8 s, pa govori glasom mobitela)." else "")
            }
            playWav(wav) { true }
        }
    }

    private fun spoken() {
        if (speaking.decrementAndGet() <= 0) {
            speaking.set(0)
            lastHeard = System.currentTimeMillis() // the silence clock starts when he stops talking
            if (running && !generating) listen()
        }
    }
}
