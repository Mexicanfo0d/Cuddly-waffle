package com.example.ailabagent

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var etPrompt: EditText
    private lateinit var etUrl: EditText
    private lateinit var btnAttachFile: Button
    private lateinit var btnRun: Button
    private lateinit var btnSettings: Button
    private lateinit var tvStatus: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var webView: WebView

    private var attachedFileName: String? = null
    private var attachedFileContent: String? = null
    private var lastGeneratedHtml: String? = null
    private var errorRetryCount = 0

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val filePickerLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { readSelectedFile(it) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etPrompt = findViewById(R.id.etPrompt)
        etUrl = findViewById(R.id.etUrl)
        btnAttachFile = findViewById(R.id.btnAttachFile)
        btnRun = findViewById(R.id.btnRun)
        btnSettings = findViewById(R.id.btnSettings)
        tvStatus = findViewById(R.id.tvStatus)
        progressBar = findViewById(R.id.progressBar)
        webView = findViewById(R.id.webView)

        setupWebView()
        loadWelcomeScreen()

        btnSettings.setOnClickListener { showApiSettingsDialog() }
        btnAttachFile.setOnClickListener { filePickerLauncher.launch("*/*") }
        btnRun.setOnClickListener {
            errorRetryCount = 0
            startAgentPipeline()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = true
        settings.builtInZoomControls = true
        settings.displayZoomControls = false

        webView.webViewClient = WebViewClient()
        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR && errorRetryCount < 2) {
                    val errText = consoleMessage.message() ?: "Unknown JS Error"
                    errorRetryCount++
                    tvStatus.text = "Обнаружена ошибка в графике, ИИ исправляет ($errorRetryCount/2)..."
                    autoFixHtmlError(errText)
                }
                return super.onConsoleMessage(consoleMessage)
            }
        }
    }

    private fun loadWelcomeScreen() {
        val welcomeHtml = """
            <!DOCTYPE html>
            <html>
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <style>
                body { font-family: sans-serif; padding: 20px; background: #121212; color: #e0e0e0; line-height: 1.5; }
                .card { background: #1e1e1e; border-radius: 12px; padding: 16px; border: 1px solid #333; }
                h3 { margin-top: 0; color: #64b5f6; }
                code { background: #2c2c2c; padding: 2px 6px; border-radius: 4px; color: #81c784; }
            </style>
            </head>
            <body>
                <div class="card">
                    <h3>Готов к обработке испытаний</h3>
                    <p>1. Нажмите <b>⚙️ API</b> и вставьте ключ (OpenAI, OpenRouter, DeepSeek, Groq или локальный сервер).</p>
                    <p>2. Прикрепите файл логов (CSV/TXT/JSON) или укажите URL источника данных.</p>
                    <p>3. Опишите задачу (например: <i>«Построй график зависимости давления от времени, найди пики и среднее значение»</i>).</p>
                </div>
            </body>
            </html>
        """.trimIndent()
        webView.loadDataWithBaseURL("https://localhost/", welcomeHtml, "text/html", "UTF-8", null)
    }

    private fun readSelectedFile(uri: Uri) {
        try {
            val inputStream = contentResolver.openInputStream(uri)
            val reader = BufferedReader(InputStreamReader(inputStream))
            val sb = StringBuilder()
            var line: String?
            var lineCount = 0
            while (reader.readLine().also { line = it } != null && lineCount < 400) {
                sb.append(line).append("\n")
                lineCount++
            }
            reader.close()
            attachedFileContent = sb.toString()
            attachedFileName = uri.lastPathSegment ?: "data_file.csv"
            btnAttachFile.text = "Файл: $attachedFileName ($lineCount стр.)"
            tvStatus.text = "Файл загружен ($lineCount строк)"
        } catch (e: Exception) {
            Toast.makeText(this, "Ошибка чтения файла: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun startAgentPipeline() {
        val prefs = getSharedPreferences("ai_agent_prefs", Context.MODE_PRIVATE)
        val apiUrl = prefs.getString("api_url", "https://openrouter.ai/api/v1/chat/completions") ?: ""
        val apiKey = prefs.getString("api_key", "") ?: ""
        val modelName = prefs.getString("model_name", "openai/gpt-4o-mini") ?: ""

        if (apiKey.isBlank() && !apiUrl.contains("localhost") && !apiUrl.contains("127.0.0.1")) {
            Toast.makeText(this, "Сначала укажите API-ключ в настройках (⚙️)", Toast.LENGTH_LONG).show()
            showApiSettingsDialog()
            return
        }

        val userTask = etPrompt.text.toString().trim()
        if (userTask.isEmpty()) {
            Toast.makeText(this, "Введите задачу для агента", Toast.LENGTH_SHORT).show()
            return
        }

        val targetUrl = etUrl.text.toString().trim()

        lifecycleScope.launch {
            setLoading(true, "Шаг 1/2: Сбор данных...")
            var fetchedWebData = ""
            if (targetUrl.isNotEmpty()) {
                fetchedWebData = fetchUrlData(targetUrl)
            }

            setLoading(true, "Шаг 2/2: Генерация программы анализа...")
            val promptPayload = buildString {
                append("ЗАДАЧА ПОЛЬЗОВАТЕЛЯ:\n$userTask\n\n")
                if (!attachedFileContent.isNullOrBlank()) {
                    append("ДАННЫЕ ИЗ ЛОКАЛЬНОГО ФАЙЛА ($attachedFileName):\n```\n$attachedFileContent\n```\n\n")
                }
                if (fetchedWebData.isNotBlank()) {
                    append("ДАННЫЕ ИЗ ИНТЕРНЕТА ($targetUrl):\n```\n$fetchedWebData\n```\n\n")
                }
                append("Сгенерируй полный, самодостаточный HTML5-документ с CSS и JavaScript, который решает задачу, считает метрики, строит интерактивный график (через CDN https://cdn.jsdelivr.net/npm/chart.js) и выводит сводную таблицу. Верни ТОЛЬКО валидный HTML-код без пояснений и без markdown-оберток ```html.")
            }

            val generatedHtml = callLlmApi(apiUrl, apiKey, modelName, promptPayload)
            setLoading(false, "Готово")

            if (generatedHtml != null) {
                val cleanHtml = extractHtml(generatedHtml)
                lastGeneratedHtml = cleanHtml
                webView.loadDataWithBaseURL("https://localhost/", cleanHtml, "text/html", "UTF-8", null)
            }
        }
    }

    private fun autoFixHtmlError(jsError: String) {
        val currentHtml = lastGeneratedHtml ?: return
        val prefs = getSharedPreferences("ai_agent_prefs", Context.MODE_PRIVATE)
        val apiUrl = prefs.getString("api_url", "https://openrouter.ai/api/v1/chat/completions") ?: ""
        val apiKey = prefs.getString("api_key", "") ?: ""
        val modelName = prefs.getString("model_name", "openai/gpt-4o-mini") ?: ""

        lifecycleScope.launch {
            setLoading(true, "Автоисправление ошибки JS...")
            val fixPrompt = """
                В твоем сгенерированном HTML/JS коде произошла ошибка выполнения в браузере:
                ОШИБКА: $jsError
                
                Исправь эту ошибку и верни ПОЛНЫЙ исправленный HTML-код целиком. Без пояснений, только чистый HTML.
                
                ИСХОДНЫЙ КОД:
                $currentHtml
            """.trimIndent()

            val fixed = callLlmApi(apiUrl, apiKey, modelName, fixPrompt)
            setLoading(false, "Код исправлен и перезапущен")
            if (fixed != null) {
                val cleanHtml = extractHtml(fixed)
                lastGeneratedHtml = cleanHtml
                webView.loadDataWithBaseURL("https://localhost/", cleanHtml, "text/html", "UTF-8", null)
            }
        }
    }

    private suspend fun fetchUrlData(urlStr: String): String = withContext(Dispatchers.IO) {
        try {
            val validUrl = if (urlStr.startsWith("http")) urlStr else "https://$urlStr"
            val req = Request.Builder()
                .url(validUrl)
                .header("User-Agent", "Mozilla/5.0 (Android 14; Mobile) AILabAgent/1.0")
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string() ?: ""
                body.take(12000)
            }
        } catch (e: Exception) {
            "Ошибка загрузки URL: ${e.message}"
        }
    }

    private suspend fun callLlmApi(apiUrl: String, apiKey: String, model: String, userPrompt: String): String? =
        withContext(Dispatchers.IO) {
            try {
                val jsonBody = JSONObject().apply {
                    put("model", model)
                    put("temperature", 0.2)
                    val messages = JSONArray().apply {
                        put(JSONObject().apply {
                            put("role", "system")
                            put("content", "Ты инженер-программист и аналитик данных испытаний. Ты создаешь автономные однофайловые HTML+JS веб-приложения с темной темой, адаптивной версткой под экран смартфона, библиотекой Chart.js для графиков и кнопкой экспорта отчета в CSV. Отвечай ТОЛЬКО чистым HTML-кодом.")
                        })
                        put(JSONObject().apply {
                            put("role", "user")
                            put("content", userPrompt)
                        })
                    }
                    put("messages", messages)
                }

                val requestBuilder = Request.Builder()
                    .url(apiUrl)
                    .post(jsonBody.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))

                if (apiKey.isNotBlank()) {
                    requestBuilder.header("Authorization", "Bearer $apiKey")
                }

                client.newCall(requestBuilder.build()).execute().use { response ->
                    val responseStr = response.body?.string() ?: ""
                    if (!response.isSuccessful) {
                        withContext(Dispatchers.Main) {
                            tvStatus.text = "Ошибка API (${response.code})"
                            Toast.makeText(this@MainActivity, "API Error: $responseStr", Toast.LENGTH_LONG).show()
                        }
                        return@withContext null
                    }
                    val jsonResp = JSONObject(responseStr)
                    val choices = jsonResp.getJSONArray("choices")
                    choices.getJSONObject(0).getJSONObject("message").getString("content")
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    tvStatus.text = "Сбой сети: ${e.message}"
                }
                null
            }
        }

    private fun extractHtml(raw: String): String {
        var text = raw.trim()
        if (text.startsWith("```html")) {
            text = text.removePrefix("```html").trim()
        } else if (text.startsWith("```")) {
            text = text.removePrefix("```").trim()
        }
        if (text.endsWith("```")) {
            text = text.removeSuffix("```").trim()
        }
        return text
    }

    private fun setLoading(loading: Boolean, statusText: String) {
        progressBar.visibility = if (loading) View.VISIBLE else View.GONE
        btnRun.isEnabled = !loading
        tvStatus.text = statusText
    }

    private fun showApiSettingsDialog() {
        val prefs = getSharedPreferences("ai_agent_prefs", Context.MODE_PRIVATE)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
        }

        val etApiUrl = EditText(this).apply {
            hint = "Endpoint URL (OpenAI / OpenRouter / Local)"
            setText(prefs.getString("api_url", "https://openrouter.ai/api/v1/chat/completions"))
        }
        val etModel = EditText(this).apply {
            hint = "Модель (напр. openai/gpt-4o-mini или qwen2.5-coder)"
            setText(prefs.getString("model_name", "openai/gpt-4o-mini"))
        }
        val etApiKey = EditText(this).apply {
            hint = "API Key (оставьте пустым для локального сервера)"
            setText(prefs.getString("api_key", ""))
        }

        layout.addView(TextView(this).apply { text = "URL API (OpenAI-совместимый):" })
        layout.addView(etApiUrl)
        layout.addView(TextView(this).apply { text = "Имя модели:" })
        layout.addView(etModel)
        layout.addView(TextView(this).apply { text = "API Ключ:" })
        layout.addView(etApiKey)

        AlertDialog.Builder(this)
            .setTitle("Настройки ИИ-движка")
            .setView(layout)
            .setPositiveButton("Сохранить") { _, _ ->
                prefs.edit()
                    .putString("api_url", etApiUrl.text.toString().trim())
                    .putString("model_name", etModel.text.toString().trim())
                    .putString("api_key", etApiKey.text.toString().trim())
                    .apply()
                Toast.makeText(this, "Настройки сохранены", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }
}
