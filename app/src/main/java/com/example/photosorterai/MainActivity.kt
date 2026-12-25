package com.example.photosorterai

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.location.Geocoder
import android.location.Location
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.method.ScrollingMovementMethod
import android.view.Gravity
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.label.ImageLabeler
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import kotlin.coroutines.resume

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvSelectedFolder: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var btnStart: Button
    private lateinit var btnUndo: Button

    private var targetFolder: File = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Camera")
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        uri?.let {
            val path = it.path?.substringAfter("primary:") ?: return@let
            targetFolder = File(Environment.getExternalStorageDirectory(), path)
            tvSelectedFolder.text = "Папка: ${targetFolder.absolutePath}"
        }
    }

    data class PhotoMeta(
        val file: File,
        val timestamp: Long,
        val year: String,
        val yearMonth: String,
        val lat: Double?,
        val lon: Double?
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 44, 44, 44)
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val title = TextView(this).apply {
            text = "ИИ Сортировщик: Годы и Поездки"
            textSize = 20f
            setPadding(0, 0, 0, 20)
        }

        tvSelectedFolder = TextView(this).apply {
            text = "Папка: ${targetFolder.absolutePath}"
            textSize = 13f
            setPadding(0, 0, 0, 16)
        }

        val btnSelectFolder = Button(this).apply {
            text = "1. Выбрать папку с фото"
            setOnClickListener {
                if (checkStoragePermission()) {
                    folderPicker.launch(null)
                } else {
                    requestStoragePermission()
                }
            }
        }

        btnStart = Button(this).apply {
            text = "2. Разложить по годам и поездкам"
            setOnClickListener {
                if (checkStoragePermission()) {
                    startSmartSorting()
                } else {
                    requestStoragePermission()
                }
            }
        }

        btnUndo = Button(this).apply {
            text = "Вернуть всё назад (Отмена)"
            setOnClickListener {
                if (checkStoragePermission()) {
                    undoSorting()
                } else {
                    requestStoragePermission()
                }
            }
        }

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 24, 0, 16) }
            max = 100
            progress = 0
        }

        tvStatus = TextView(this).apply {
            text = "Как работает:\n" +
                   "• Раскладывает фото по Годам (2026, 2025...), а внутри определяет Поездки (по GPS и датам), Документы, Скриншоты и Повседневные.\n" +
                   "• Похожие кадры и дубли складывает отдельно в папку «Дубликаты» без удаления.\n" +
                   "• Кнопка «Вернуть всё назад» соберёт фото из подпапок обратно в корень выбранной папки."
            textSize = 13f
            movementMethod = ScrollingMovementMethod()
        }

        layout.addView(title)
        layout.addView(tvSelectedFolder)
        layout.addView(btnSelectFolder)
        layout.addView(btnStart)
        layout.addView(btnUndo)
        layout.addView(progressBar)
        layout.addView(tvStatus)

        setContentView(layout)
    }

    private fun checkStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
            intent.data = Uri.parse("package:$packageName")
            startActivity(intent)
            Toast.makeText(this, "Разрешите доступ ко всем файлам", Toast.LENGTH_LONG).show()
        } else {
            requestPermissions(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
                101
            )
        }
    }

    private fun undoSorting() {
        btnStart.isEnabled = false
        btnUndo.isEnabled = false
        tvStatus.text = "Собираю все фото обратно в ${targetFolder.name}..."

        scope.launch {
            val restoredCount = withContext(Dispatchers.IO) {
                var count = 0
                val subDirs = targetFolder.listFiles()?.filter { it.isDirectory } ?: emptyList()
                for (dir in subDirs) {
                    dir.walkBottomUp().forEach { item ->
                        if (item.isFile && item.extension.lowercase() in listOf("jpg", "jpeg", "png", "webp")) {
                            var dest = File(targetFolder, item.name)
                            if (dest.exists()) {
                                dest = File(targetFolder, "${System.currentTimeMillis()}_${item.name}")
                            }
                            if (item.renameTo(dest)) count++
                        } else if (item.isDirectory && item != targetFolder && item.listFiles()?.isEmpty() == true) {
                            item.delete()
                        }
                    }
                }
                count
            }
            tvStatus.text = "Готово! Возвращено файлов обратно: $restoredCount.\nТеперь можно заново запустить сортировку."
            btnStart.isEnabled = true
            btnUndo.isEnabled = true
        }
    }

    private fun startSmartSorting() {
        btnStart.isEnabled = false
        btnUndo.isEnabled = false

        scope.launch {
            val files = withContext(Dispatchers.IO) {
                targetFolder.listFiles()?.filter {
                    it.isFile && it.extension.lowercase() in listOf("jpg", "jpeg", "png", "webp")
                }?.sortedBy { it.lastModified() } ?: emptyList()
            }

            if (files.isEmpty()) {
                tvStatus.text = "В выбранной папке нет новых изображений.\n(Если фото уже разложены по подпапкам, нажмите «Вернуть всё назад»)."
                btnStart.isEnabled = true
                btnUndo.isEnabled = true
                return@launch
            }

            tvStatus.text = "Анализирую даты и GPS-координаты (${files.size} фото)..."
            progressBar.max = files.size
            progressBar.progress = 0

            val metas = withContext(Dispatchers.IO) {
                files.map { extractPhotoMeta(it) }
            }

            // Определяем домашнюю точку (медиана координат, где больше всего снимков)
            val validCoords = metas.filter { it.lat != null && it.lon != null }
            val homeLat = if (validCoords.isNotEmpty()) validCoords.map { it.lat!! }.sorted()[validCoords.size / 2] else null
            val homeLon = if (validCoords.isNotEmpty()) validCoords.map { it.lon!! }.sorted()[validCoords.size / 2] else null

            val geocoder = Geocoder(this@MainActivity, Locale("ru", "RU"))
            val cityCache = mutableMapOf<String, String>()

            val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val faceDetector = FaceDetection.getClient(
                FaceDetectorOptions.Builder().setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST).build()
            )
            val imageLabeler = ImageLabeling.getClient(
                ImageLabelerOptions.Builder().setConfidenceThreshold(0.65f).build()
            )

            val seenHashes = mutableListOf<Long>()
            val reportStats = mutableMapOf<String, Int>()
            var duplicatesCount = 0

            for ((index, meta) in metas.withIndex()) {
                tvStatus.text = "Разбираю ${index + 1} из ${metas.size}: ${meta.file.name}"

                val subPath = withContext(Dispatchers.Default) {
