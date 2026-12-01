package com.example.anidld

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    private lateinit var channelEdit: EditText
    private lateinit var animeEdit: EditText
    private lateinit var statusText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var downloadBtn: Button
    private lateinit var loginBtn: Button
    private lateinit var prefs: SharedPreferences

    private val requestPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != DownloadService.BROADCAST) return
            statusText.text = intent.getStringExtra(DownloadService.EXTRA_TEXT)
            val progress = intent.getIntExtra(DownloadService.EXTRA_PROGRESS, -1)
            progressBar.isIndeterminate = false
            progressBar.progress = if (progress in 0..100) progress else 0
            downloadBtn.isEnabled = intent.getBooleanExtra(DownloadService.EXTRA_DONE, false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences("anidld", MODE_PRIVATE)
        channelEdit = findViewById(R.id.channelEdit)
        animeEdit = findViewById(R.id.animeEdit)
        statusText = findViewById(R.id.statusText)
        progressBar = findViewById(R.id.progressBar)
        downloadBtn = findViewById(R.id.downloadBtn)
        loginBtn = findViewById(R.id.loginBtn)

        channelEdit.setText(prefs.getString(KEY_CHANNEL, ""))
        animeEdit.setText(prefs.getString(KEY_ANIME, ""))
        if (prefs.getBoolean(LoginActivity.KEY_LOGGED_IN, false)) {
            loginBtn.text = "Telegram: вы вошли"
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        findViewById<Button>(R.id.scanBtn).setOnClickListener { scan() }
        downloadBtn.setOnClickListener { startDownload() }
        loginBtn.setOnClickListener {
            startActivity(Intent(this, LoginActivity::class.java))
        }
        findViewById<Button>(R.id.cancelBtn).setOnClickListener {
            sendBroadcast(Intent(DownloadService.ACTION_CANCEL).setPackage(packageName))
            statusText.text = "Отмена..."
            progressBar.progress = 0
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(DownloadService.BROADCAST)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
    }

    override fun onStop() {
        unregisterReceiver(receiver)
        super.onStop()
    }

    private fun resolveInput(): Pair<String, String> {
        val typedChannel = channelEdit.text.toString().trim()
        var typedAnime = animeEdit.text.toString().trim()

        val normalized = TelegramScraper.normalizeChannel(typedChannel)
        val looksLikeUsername = normalized.matches(Regex("[A-Za-z0-9_]{3,32}"))

        if (normalized.isNotBlank() && !looksLikeUsername) {
            if (typedAnime.isBlank()) {
                typedAnime = typedChannel
                animeEdit.setText(typedAnime)
            }
            channelEdit.setText("")
        }

        val channel = if (normalized.isNotBlank() && looksLikeUsername) {
            normalized
        } else {
            TelegramScraper.normalizeChannel(prefs.getString(KEY_CHANNEL, "").orEmpty())
        }

        val animeName = if (typedAnime.isBlank()) {
            ""
        } else {
            val extracted = EpisodeParser.extractAnimeName(typedAnime)
            if (extracted != typedAnime) animeEdit.setText(extracted)
            extracted
        }

        if (channel.isNotBlank()) {
            prefs.edit().putString(KEY_CHANNEL, channel).apply()
            channelEdit.setText(channel)
        }
        if (animeName.isNotBlank()) {
            prefs.edit().putString(KEY_ANIME, animeName).apply()
        }

        return channel to animeName
    }

    private fun scan() {
        val (channel, anime) = resolveInput()
        if (channel.isBlank()) {
            Toast.makeText(this, "Укажите канал один раз — он сохранится", Toast.LENGTH_SHORT).show()
            channelEdit.requestFocus()
            return
        }

        progressBar.isIndeterminate = true
        statusText.text = "Ищу видео..."
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val episodes = if (prefs.getBoolean(LoginActivity.KEY_LOGGED_IN, false)) {
                        val tg = TgTdlib.fetchMessages(
                            this@MainActivity,
                            prefs.getInt(LoginActivity.KEY_API_ID, 0),
                            prefs.getString(LoginActivity.KEY_API_HASH, "").orEmpty(),
                            channel
                        ) { message ->
                            lifecycleScope.launch(Dispatchers.Main) { statusText.text = message }
                        }
                        EpisodeParser.parse<TgTdlib.Message>(tg, anime) { msg ->
                            EpisodeParser.Location(fileId = msg.fileId)
                        }
                    } else {
                        val web = TelegramScraper.fetchMessages(channel, 40)
                        EpisodeParser.parse<TelegramScraper.RawMessage>(web, anime) { msg ->
                            EpisodeParser.Location(url = msg.videoUrl)
                        }
                    }

                    if (episodes.isEmpty()) {
                        "Ничего не найдено. Ожидаемый формат: Название ✔️ 10 серия 2 сезон"
                    } else {
                        "Найдено серий: ${episodes.size}\n" + episodes.joinToString("\n") {
                            "С${it.season}E${String.format("%02d", it.number)} — ${it.title}"
                        }
                    }
                } catch (e: Exception) {
                    "Ошибка: ${e.message}"
                }
            }
            statusText.text = result
            progressBar.isIndeterminate = false
            progressBar.progress = 0
        }
    }

    private fun startDownload() {
        val (channel, anime) = resolveInput()
        if (channel.isBlank()) {
            Toast.makeText(this, "Укажите канал один раз — он сохранится", Toast.LENGTH_SHORT).show()
            channelEdit.requestFocus()
            return
        }

        val intent = Intent(this, DownloadService::class.java).apply {
            action = DownloadService.ACTION_START
            putExtra(DownloadService.EXTRA_CHANNEL, channel)
            putExtra(DownloadService.EXTRA_ANIME, anime)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        statusText.text = "Загрузка запущена. Все серии скачиваются по порядку — следите за уведомлением."
        progressBar.progress = 0
        downloadBtn.isEnabled = false
    }

    companion object {
        private const val KEY_CHANNEL = "channel"
        private const val KEY_ANIME = "anime"
    }
}
