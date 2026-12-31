package com.f0x1d.logfox.feature.crashes.presentation.ai

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.f0x1d.logfox.feature.crashes.presentation.databinding.ActivityCrashAiExplainBinding
import com.f0x1d.logfox.feature.strings.Strings
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optional second opinion for a crash: asks a remote, OpenAI-compatible chat completion endpoint
 * to explain the diagnosis the on-device rules already produced.
 *
 * Nothing is bundled and nothing is automatic: the app ships no model, the endpoint / model /
 * key are entered by the user, the key is kept in this app's private preferences only, and a
 * request is made only when the button is tapped. Every failure (no key, HTTP error, timeout,
 * malformed JSON) is shown inline - the on-device diagnosis on the crash screen stays the
 * primary answer and never depends on this screen.
 */
class CrashAiExplainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "crash_ai"
        const val KEY_ENDPOINT = "endpoint"
        const val KEY_MODEL = "model"
        const val KEY_API_KEY = "api_key"

        const val DEFAULT_ENDPOINT = "https://api.openai.com/v1"
        const val DEFAULT_MODEL = "gpt-4o-mini"

        internal const val EXTRA_DIAGNOSIS = "diagnosis"
        internal const val EXTRA_LOG_HEAD = "log_head"

        const val MAX_DIAGNOSIS_CHARS = 4_000
        const val MAX_LOG_CHARS = 6_000
        const val MAX_RESPONSE_CHARS = 8_000
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 90_000

        const val SYSTEM_PROMPT =
            "你是 Android 崩溃分析助手。用户会给出一个已经由本地规则引擎得出的崩溃诊断，以及崩溃日志的开头。\n" +
                "请用简洁的中文给出：1) 最可能的根因；2) 支撑它的关键证据；3) 三条可以直接执行的修复动作。\n" +
                "只根据给出的内容推理，不要编造日志里不存在的信息；证据不足时直接说明还缺什么。"
    }

    private lateinit var binding: ActivityCrashAiExplainBinding

    /** One request at a time; a second tap while a request is in flight is ignored. */
    private val busy = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityCrashAiExplainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.crashAiScroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.crashAiToolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        binding.crashAiEndpoint.setText(prefs.getString(KEY_ENDPOINT, DEFAULT_ENDPOINT))
        binding.crashAiModel.setText(prefs.getString(KEY_MODEL, DEFAULT_MODEL))
        binding.crashAiKey.setText(prefs.getString(KEY_API_KEY, ""))

        binding.crashAiGenerate.setOnClickListener { explain() }
        binding.crashAiCopy.setOnClickListener { copyResult() }
        binding.crashAiCopy.isEnabled = false
    }

    private fun explain() {
        val endpoint = binding.crashAiEndpoint.text?.toString().orEmpty().trim()
        val model = binding.crashAiModel.text?.toString().orEmpty().trim()
        val key = binding.crashAiKey.text?.toString().orEmpty().trim()

        if (endpoint.isEmpty() || model.isEmpty() || key.isEmpty()) {
            binding.crashAiResult.setText(Strings.crash_ai_need_config)
            return
        }

        val diagnosis = intent.getStringExtra(EXTRA_DIAGNOSIS).orEmpty().trim()
        val logHead = intent.getStringExtra(EXTRA_LOG_HEAD).orEmpty().trim()

        if (diagnosis.isEmpty() && logHead.isEmpty()) {
            binding.crashAiResult.setText(Strings.crash_ai_empty_diagnosis)
            return
        }

        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_ENDPOINT, endpoint)
            .putString(KEY_MODEL, model)
            .putString(KEY_API_KEY, key)
            .apply()

        if (!busy.compareAndSet(false, true)) return

        binding.crashAiGenerate.isEnabled = false
        binding.crashAiCopy.isEnabled = false
        binding.crashAiResult.setText(Strings.crash_ai_busy)

        val prompt = buildString {
            if (diagnosis.isNotEmpty()) {
                append("== 本地规则诊断 ==\n")
                append(diagnosis.take(MAX_DIAGNOSIS_CHARS))
                append("\n\n")
            }
            if (logHead.isNotEmpty()) {
                append("== 崩溃日志开头 ==\n")
                append(logHead.take(MAX_LOG_CHARS))
            }
        }

        Thread {
            val outcome = runCatching { request(endpoint, model, key, prompt) }

            runOnUiThread {
                busy.set(false)

                if (isFinishing || isDestroyed) return@runOnUiThread

                binding.crashAiGenerate.isEnabled = true

                outcome.fold(
                    onSuccess = { text ->
                        binding.crashAiResult.text = text
                        binding.crashAiCopy.isEnabled = text.isNotBlank()
                    },
                    onFailure = { error ->
                        val message = error.message?.take(300) ?: error.javaClass.simpleName
                        binding.crashAiResult.text =
                            getString(Strings.crash_ai_error, message)
                    },
                )
            }
        }.start()
    }

    private fun request(endpoint: String, model: String, key: String, prompt: String): String {
        val base = endpoint.trimEnd('/')
        val url = URL(if (base.endsWith("/chat/completions")) base else "$base/chat/completions")

        val payload = JSONObject().apply {
            put("model", model)
            put("temperature", 0.2)
            put("max_tokens", 900)
            put(
                "messages",
                JSONArray().apply {
                    put(JSONObject().apply { put("role", "system"); put("content", SYSTEM_PROMPT) })
                    put(JSONObject().apply { put("role", "user"); put("content", prompt) })
                },
            )
        }.toString()

        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Authorization", "Bearer $key")
        }

        try {
            connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }

            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()

            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code: ${text.take(300)}")
            }

            val content = parseContent(text) ?: throw IllegalStateException("empty response")

            return content.take(MAX_RESPONSE_CHARS)
        } finally {
            connection.disconnect()
        }
    }

    /** Chat completions answer: `choices[0].message.content` (or the older `choices[0].text`). */
    private fun parseContent(text: String): String? = runCatching {
        val root = JSONObject(text)
        val choices = root.optJSONArray("choices")
        val first = choices?.optJSONObject(0)

        first?.optJSONObject("message")?.optString("content")?.takeIf { it.isNotBlank() }
            ?: first?.optString("text")?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun copyResult() {
        val text = binding.crashAiResult.text?.toString().orEmpty()

        if (text.isBlank()) return

        val clipboard = getSystemService(ClipboardManager::class.java)

        clipboard?.setPrimaryClip(ClipData.newPlainText(getString(Strings.crash_ai_explain), text))

        Toast.makeText(this, Strings.crash_ai_copied, Toast.LENGTH_SHORT).show()
    }

}

/** Builds the intent for the screen; the diagnosis and the log head are capped there. */
internal fun crashAiExplainIntent(context: Context, diagnosis: String?, logHead: String?): Intent =
    Intent(context, CrashAiExplainActivity::class.java)
        // Capped before the extras cross the Binder transaction (~1 MB limit): the activity
        // caps them again when it builds the prompt, but by then the extras were already sent,
        // so a large ANR / dropbox log threw TransactionTooLargeException in startActivity.
        .putExtra(
            CrashAiExplainActivity.EXTRA_DIAGNOSIS,
            diagnosis.orEmpty().take(CrashAiExplainActivity.MAX_DIAGNOSIS_CHARS),
        )
        .putExtra(
            CrashAiExplainActivity.EXTRA_LOG_HEAD,
            logHead.orEmpty().take(CrashAiExplainActivity.MAX_LOG_CHARS),
        )
