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
            text = "ИИ Сортировщик v2.0"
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
            text = "2. Разложить по годам и темам"
            setOnClickListener {
                if (checkStoragePermission()) {
                    startSmartSorting()
                } else {
                    requestStoragePermission()
                }
            }
        }

        btnUndo = Button(this).apply {
            text = "Вернуть разложенное назад (Отмена)"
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
            text = "Как работает v2.0:\n" +
                   "• Игнорирует удалённые фото из корзины (.trashed).\n" +
                   "• Делит документы по смыслу: Мед_документы, Чеки_и_Квитки, Графики_и_Расписания, Документы_Прочее.\n" +
                   "• Определяет поездки по GPS, людей, природу и машины.\n" +
                   "• Не трогает ваши личные папки при нажатии «Отмена»."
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
        tvStatus.text = "Собираю фото из папок программы обратно в ${targetFolder.name}..."

        scope.launch {
            val restoredCount = withContext(Dispatchers.IO) {
                var count = 0
                val subDirs = targetFolder.listFiles()?.filter {
                    it.isDirectory && (it.name == "Дубликаты" || it.name.matches(Regex("^20\\d{2}$")))
                } ?: emptyList()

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
            tvStatus.text = "Готово! Возвращено файлов обратно: $restoredCount.\nВаши личные папки не затронуты."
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
                    it.isFile &&
                    !it.name.startsWith(".") &&
                    !it.name.startsWith(".trashed") &&
                    it.extension.lowercase() in listOf("jpg", "jpeg", "png", "webp")
                }?.sortedBy { it.lastModified() } ?: emptyList()
            }

            if (files.isEmpty()) {
                tvStatus.text = "В выбранной папке нет новых изображений.\n(Если фото уже разложены по годам, нажмите «Вернуть разложенное назад»)."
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
                    val bitmap = decodeSampledBitmap(meta.file, 640, 640) ?: return@withContext "${meta.year}/Разное"

                    val hash = calculateDHash(bitmap)
                    val isDuplicate = seenHashes.any { hammingDistance(it, hash) <= 5 }
                    if (isDuplicate) {
                        return@withContext "Дубликаты"
                    }
                    seenHashes.add(hash)

                    val lowerName = meta.file.name.lowercase()
                    if (lowerName.contains("screenshot") || lowerName.contains("screen")) {
                        return@withContext "${meta.year}/Скриншоты"
                    }

                    if (homeLat != null && homeLon != null && meta.lat != null && meta.lon != null) {
                        val results = FloatArray(1)
                        Location.distanceBetween(homeLat, homeLon, meta.lat, meta.lon, results)
                        if (results.first() > 40_000f) {
                            val city = resolveCityName(geocoder, meta.lat, meta.lon, cityCache)
                            val tripFolder = if (city.isNotEmpty()) "Поездка_${city}_${meta.yearMonth}" else "Поездка_${meta.yearMonth}"
                            return@withContext "${meta.year}/$tripFolder"
                        }
                    }

                    val inputImage = InputImage.fromBitmap(bitmap, 0)

                    val recognizedText = recognizeFullText(textRecognizer, inputImage)
                    if (recognizedText.length > 35) {
                        val docCategory = classifyDocumentByText(recognizedText)
                        return@withContext "${meta.year}/$docCategory"
                    }

                    val hasFaces = detectFaces(faceDetector, inputImage)
                    if (hasFaces) return@withContext "${meta.year}/Люди"

                    val labels = labelImage(imageLabeler, inputImage)
                    when {
                        labels.any { it in listOf("Car", "Vehicle", "Motorcycle", "Truck", "Bus") } -> "${meta.year}/Машины"
                        labels.any { it in listOf("Plant", "Tree", "Flower", "Forest", "Mountain", "Sky", "Water", "Lake", "River", "Beach", "Nature") } -> "${meta.year}/Природа"
                        else -> "${meta.year}/Повседневные_${meta.yearMonth}"
                    }
                }

                withContext(Dispatchers.IO) {
                    val destDir = File(targetFolder, subPath)
                    if (!destDir.exists()) destDir.mkdirs()

                    var destFile = File(destDir, meta.file.name)
                    if (destFile.exists()) {
                        destFile = File(destDir, "${System.currentTimeMillis()}_${meta.file.name}")
                    }

                    if (meta.file.renameTo(destFile)) {
                        if (subPath == "Дубликаты") {
                            duplicatesCount++
                        } else {
                            reportStats[subPath] = (reportStats[subPath] ?: 0) + 1
                        }
                    }
                }

                progressBar.progress = index + 1
            }

            val summary = StringBuilder("Готово! Отчёт по сортировке:\n\n")
            summary.append("• Дубликаты (отдельно): $duplicatesCount шт.\n")
            reportStats.toSortedMap().forEach { (folder, count) ->
                summary.append("• $folder: $count шт.\n")
            }

            tvStatus.text = summary.toString()
            btnStart.isEnabled = true
            btnUndo.isEnabled = true
        }
    }

    private fun classifyDocumentByText(rawText: String): String {
        val t = rawText.lowercase()

        val medKeywords = listOf(
            "анализ", "лаборатор", "гемоглобин", "лейкоцит", "эритроцит", "холестерин",
            "глюкоза", "врач", "диагноз", "рецепт", "поликлиник", "больниц", "пациент",
            "инвитро", "invitro", "гемотест", "хеликс", "ситилаб", "узи", "мрт", "кт",
            "заключение", "осмотр", "терапевт", "назначен", "таблетк", "капсул", "мг/л", "ммоль"
        )
        if (medKeywords.any { t.contains(it) }) {
            return "Мед_документы"
        }

        val receiptKeywords = listOf(
            "чек", "итого", "сумма", "кассов", "ккт", "фн ", "фд ", "фп ", "инн ", "ндс",
            "оплат", "квитанц", "перевод", "сбербанк", "сбер", "тинькофф", "втб", "альфа",
            "сбп", "руб", "коп", "наличн", "безналичн", "жкх", "электроэнерг", "водоснабж",
            "газоснабж", "лицевой счет", "лицевой счёт", "заказ", "товар", "цена"
        )
        if (receiptKeywords.any { t.contains(it) }) {
            return "Чеки_и_Квитки"
        }

        val scheduleKeywords = listOf(
            "график", "смен", "расписан", "табель", "понедельник", "вторник", "среда",
            "четверг", "пятница", "суббота", "воскресенье", "выходн", "отпуск", "дежурств",
            "рабоч", "часы", "бригад"
        )
        if (scheduleKeywords.any { t.contains(it) }) {
            return "Графики_и_Расписания"
        }

        return "Документы_Прочее"
    }

    private fun extractPhotoMeta(file: File): PhotoMeta {
        var timestamp = file.lastModified()
        var lat: Double? = null
        var lon: Double? = null

        try {
            val exif = ExifInterface(file.absolutePath)
            val dateStr = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            if (dateStr != null) {
                val parsed = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.getDefault()).parse(dateStr)
                if (parsed != null) timestamp = parsed.time
            }
            val latLong = exif.latLong
            if (latLong != null && latLong.size == 2) {
                lat = latLong.first()
                lon = latLong.last()
            }
        } catch (_: Exception) {
        }

        val date = Date(timestamp)
        val year = SimpleDateFormat("yyyy", Locale.getDefault()).format(date)
        val yearMonth = SimpleDateFormat("yyyy-MM", Locale.getDefault()).format(date)
        return PhotoMeta(file, timestamp, year, yearMonth, lat, lon)
    }

    @Suppress("DEPRECATION")
    private fun resolveCityName(geocoder: Geocoder, lat: Double, lon: Double, cache: MutableMap<String, String>): String {
        val key = String.format(Locale.US, "%.1f_%.1f", lat, lon)
        cache[key]?.let { return it }

        return try {
            val addresses = geocoder.getFromLocation(lat, lon, 1)
            val rawName = addresses?.firstOrNull()?.locality
                ?: addresses?.firstOrNull()?.subAdminArea
                ?: addresses?.firstOrNull()?.adminArea
                ?: ""
            val cleanName = rawName.replace(Regex("[^a-zA-Zа-яА-Я0-9_-]"), "")
            cache[key] = cleanName
            cleanName
        } catch (_: Exception) {
            ""
        }
    }

    private fun decodeSampledBitmap(file: File, reqWidth: Int, reqHeight: Int): Bitmap? {
        return try {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, options)
            var inSampleSize = 1
            if (options.outHeight > reqHeight || options.outWidth > reqWidth) {
                val halfHeight = options.outHeight / 2
                val halfWidth = options.outWidth / 2
                while (halfHeight / inSampleSize >= reqHeight && halfWidth / inSampleSize >= reqWidth) {
                    inSampleSize *= 2
                }
            }
            options.inJustDecodeBounds = false
            options.inSampleSize = inSampleSize
            BitmapFactory.decodeFile(file.absolutePath, options)
        } catch (_: Exception) {
            null
        }
    }

    private fun calculateDHash(bitmap: Bitmap): Long {
        val scaled = Bitmap.createScaledBitmap(bitmap, 9, 8, true)
        var hash = 0L
        for (y in 0 until 8) {
            for (x in 0 until 8) {
                val leftPixel = scaled.getPixel(x, y)
                val rightPixel = scaled.getPixel(x + 1, y)
                val leftGray = (Color.red(leftPixel) + Color.green(leftPixel) + Color.blue(leftPixel)) / 3
                val rightGray = (Color.red(rightPixel) + Color.green(rightPixel) + Color.blue(rightPixel)) / 3
                if (leftGray < rightGray) {
                    hash = hash or (1L shl (y * 8 + x))
                }
            }
        }
        return hash
    }

    private fun hammingDistance(hash1: Long, hash2: Long): Int {
        return java.lang.Long.bitCount(hash1 xor hash2)
    }

    private suspend fun detectFaces(detector: FaceDetector, image: InputImage): Boolean =
        suspendCancellableCoroutine { cont ->
            detector.process(image)
                .addOnSuccessListener { faces -> cont.resume(faces.isNotEmpty()) }
                .addOnFailureListener { cont.resume(false) }
        }

    private suspend fun recognizeFullText(recognizer: TextRecognizer, image: InputImage): String =
        suspendCancellableCoroutine { cont ->
            recognizer.process(image)
                .addOnSuccessListener { visionText -> cont.resume(visionText.text) }
                .addOnFailureListener { cont.resume("") }
        }

    private suspend fun labelImage(labeler: ImageLabeler, image: InputImage): List<String> =
        suspendCancellableCoroutine { cont ->
            labeler.process(image)
                .addOnSuccessListener { labels -> cont.resume(labels.map { it.text }) }
                .addOnFailureListener { cont.resume(emptyList()) }
        }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
