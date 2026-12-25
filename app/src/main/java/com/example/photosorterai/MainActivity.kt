package com.example.photosorterai

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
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
    private lateinit var switchByDate: Switch

    private var targetFolder: File = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private val folderPicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        uri?.let {
            val path = it.path?.substringAfter("primary:") ?: return@let
            targetFolder = File(Environment.getExternalStorageDirectory(), path)
            tvSelectedFolder.text = "Папка: ${targetFolder.absolutePath}"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
            gravity = Gravity.CENTER_HORIZONTAL
        }

        val title = TextView(this).apply {
            text = "ИИ Сортировщик Фото"
            textSize = 22f
            setPadding(0, 0, 0, 32)
        }

        tvSelectedFolder = TextView(this).apply {
            text = "Папка: ${targetFolder.absolutePath}"
            textSize = 14f
            setPadding(0, 0, 0, 16)
        }

        val btnSelectFolder = Button(this).apply {
            text = "Выбрать папку с фото"
            setOnClickListener {
                if (checkStoragePermission()) {
                    folderPicker.launch(null)
                } else {
                    requestStoragePermission()
                }
            }
        }

        switchByDate = Switch(this).apply {
            text = "Делить внутри категорий по Годам и Месяцам"
            isChecked = false
            setPadding(0, 32, 0, 32)
        }

        btnStart = Button(this).apply {
            text = "Запустить ИИ-сортировку"
            setOnClickListener {
                if (checkStoragePermission()) {
                    startSorting()
                } else {
                    requestStoragePermission()
                }
            }
        }

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 32, 0, 16) }
            max = 100
            progress = 0
        }

                tvStatus = TextView(this).apply {
            text = "Как пользоваться:\n" +
                   "1. Нажмите «Выбрать папку с фото» и зайдите внутрь конкретной папки (например, DCIM/Camera или Download).\n" +
                   "2. Программа проверяет только выбранную папку, не заглядывая в подпапки.\n" +
                   "3. Дубликаты не удаляются, а складываются в папку «Дубликаты»."
            textSize = 14f
        }


        layout.addView(title)
        layout.addView(tvSelectedFolder)
        layout.addView(btnSelectFolder)
        layout.addView(switchByDate)
        layout.addView(btnStart)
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

    private fun startSorting() {
        btnStart.isEnabled = false
        val splitByDate = switchByDate.isChecked

        scope.launch {
            val files = withContext(Dispatchers.IO) {
                targetFolder.listFiles()?.filter {
                    it.isFile && it.extension.lowercase() in listOf("jpg", "jpeg", "png", "webp")
                } ?: emptyList()
            }

            if (files.isEmpty()) {
                tvStatus.text = "В выбранной папке нет изображений."
                btnStart.isEnabled = true
                return@launch
            }

            progressBar.max = files.size
            progressBar.progress = 0

            val faceDetector = FaceDetection.getClient(
                FaceDetectorOptions.Builder()
                    .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                    .build()
            )
            val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val imageLabeler = ImageLabeling.getClient(
                ImageLabelerOptions.Builder()
                    .setConfidenceThreshold(0.65f)
                    .build()
            )

            val seenHashes = mutableListOf<Long>()
            var duplicatesCount = 0
            var sortedCount = 0

            for ((index, file) in files.withIndex()) {
                tvStatus.text = "Обработка ${index + 1} из ${files.size}: ${file.name}"

                val category = withContext(Dispatchers.Default) {
                    val bitmap = decodeSampledBitmap(file, 512, 512) ?: return@withContext "Разное"

                    val hash = calculateDHash(bitmap)
                    val isDuplicate = seenHashes.any { hammingDistance(it, hash) <= 4 }
                    if (isDuplicate) {
                        return@withContext "Дубликаты"
                    }
                    seenHashes.add(hash)

                    if (file.name.lowercase().contains("screenshot") || file.name.lowercase().contains("screen")) {
                        return@withContext "Скриншоты"
                    }

                    val inputImage = InputImage.fromBitmap(bitmap, 0)

                    val hasFaces = detectFaces(faceDetector, inputImage)
                    if (hasFaces) return@withContext "Люди"

                    val textLength = recognizeTextLength(textRecognizer, inputImage)
                    if (textLength > 45) return@withContext "Документы_и_Чеки"

                    val labels = labelImage(imageLabeler, inputImage)
                    when {
                        labels.any { it in listOf("Car", "Vehicle", "Motorcycle", "Truck", "Bus", "Wheel", "Tire") } -> "Машины"
                        labels.any { it in listOf("Plant", "Tree", "Flower", "Forest", "Mountain", "Sky", "Water", "Lake", "River", "Beach", "Nature") } -> "Природа"
                        else -> "Разное"
                    }
                }

                withContext(Dispatchers.IO) {
                    val destDir = if (category == "Дубликаты" || !splitByDate) {
                        File(targetFolder, category)
                    } else {
                        val dateFolder = getPhotoYearMonth(file)
                        File(File(targetFolder, category), dateFolder)
                    }

                    if (!destDir.exists()) destDir.mkdirs()

                    var destFile = File(destDir, file.name)
                    if (destFile.exists()) {
                        destFile = File(destDir, "${System.currentTimeMillis()}_${file.name}")
                    }

                    if (file.renameTo(destFile)) {
                        if (category == "Дубликаты") duplicatesCount++ else sortedCount++
                    }
                }

                progressBar.progress = index + 1
            }

            tvStatus.text = "Готово!\nРассортировано: $sortedCount\nНайдено дубликатов (сложены отдельно): $duplicatesCount"
            btnStart.isEnabled = true
        }
    }

        private fun getPhotoYearMonth(file: File): String {
        return try {
            val exif = ExifInterface(file.absolutePath)
            val dateStr = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            if (dateStr != null && dateStr.length >= 7) {
                dateStr.substring(0, 7).replace(":", "-")
            } else {
                SimpleDateFormat("yyyy-MM", Locale.getDefault()).format(Date(file.lastModified()))
            }
        } catch (e: Exception) {
            SimpleDateFormat("yyyy-MM", Locale.getDefault()).format(Date(file.lastModified()))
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
        } catch (e: Exception) {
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

    private suspend fun recognizeTextLength(recognizer: TextRecognizer, image: InputImage): Int =
        suspendCancellableCoroutine { cont ->
            recognizer.process(image)
                .addOnSuccessListener { visionText -> cont.resume(visionText.text.length) }
                .addOnFailureListener { cont.resume(0) }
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
