package com.example.phenocam

import android.content.ContentUris
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.*
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.toColorInt
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import java.io.File
import java.io.FileWriter
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : AppCompatActivity() {

    private lateinit var spinnerCropType: Spinner
    private lateinit var layoutPlaceholder: View
    private lateinit var ivPhotoPreview: ImageView
    private lateinit var ivOverlay: ImageView
    private lateinit var tvCoinStatus: TextView
    private lateinit var btnUploadPhoto: Button
    private lateinit var btnMeasure: Button
    private lateinit var layoutResult: View
    private lateinit var tvLeafAreaResult: TextView
    private lateinit var tvPixelCount: TextView
    private lateinit var tvTally: TextView
    private lateinit var btnNextLeaf: Button
    private lateinit var btnSavePlant: Button

    private var currentPhotoBitmap: Bitmap? = null
    private var currentLeafAreaCm2 = 0.0
    private var totalPlantAreaCm2 = 0.0
    private var leafCount = 0
    private var coinDetected = false

    private val coinRealDiameterMm = 24.0
    private var pixelsPerMm = 0.0

    private val storagePermissionCode = 100

    companion object {
        private const val TAG = "PhenoCam"
        private const val CSV_HEADER = "Timestamp,Crop_Type,Leaf_Count,Total_Area_cm2\n"
        private const val CSV_FILE_NAME = "PhenoCam_Data.csv"
        private val CROP_LIST = arrayOf(
            "Select Crop Type",
            "Tomato",
            "Crop 2",
            "Crop 3",
            "Crop 4"
        )

        // Multi-color HSV ranges to detect:
        // Green — healthy leaf
        // Yellow-green — mildly stressed leaf
        // Yellow — yellowing leaf
        // Brown — browning/withering leaf
        private val HSV_RANGES = listOf(
            Pair(Scalar(25.0, 30.0, 30.0), Scalar(95.0, 255.0, 255.0)),  // Green + Yellow-green
            Pair(Scalar(10.0, 30.0, 30.0), Scalar(25.0, 255.0, 200.0)),  // Yellow
            Pair(Scalar(0.0, 20.0, 20.0), Scalar(20.0, 180.0, 160.0)),   // Brown
            Pair(Scalar(160.0, 20.0, 20.0), Scalar(180.0, 180.0, 160.0)) // Dark brown (wraps hue)
        )
    }

    private val photoPickerLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            handlePhotoSelected(uri)
        } else {
            Toast.makeText(this,
                getString(R.string.error_no_photo_selected),
                Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        if (!OpenCVLoader.initLocal()) {
            Toast.makeText(this,
                getString(R.string.error_opencv_failed),
                Toast.LENGTH_LONG).show()
            finish()
            return
        }

        requestStoragePermission()
        bindViews()
        setupCropSpinner()
        setupButtons()
    }

    private fun bindViews() {
        spinnerCropType   = findViewById(R.id.spinner_crop_type)
        layoutPlaceholder = findViewById(R.id.layout_placeholder)
        ivPhotoPreview    = findViewById(R.id.iv_photo_preview)
        ivOverlay         = findViewById(R.id.iv_overlay)
        tvCoinStatus      = findViewById(R.id.tv_coin_status)
        btnUploadPhoto    = findViewById(R.id.btn_upload_photo)
        btnMeasure        = findViewById(R.id.btn_measure)
        layoutResult      = findViewById(R.id.layout_result)
        tvLeafAreaResult  = findViewById(R.id.tv_leaf_area_result)
        tvPixelCount      = findViewById(R.id.tv_pixel_count)
        tvTally           = findViewById(R.id.tv_tally)
        btnNextLeaf       = findViewById(R.id.btn_next_leaf)
        btnSavePlant      = findViewById(R.id.btn_save_plant)
    }

    private fun setupCropSpinner() {
        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            CROP_LIST
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerCropType.adapter = adapter
    }

    private fun setupButtons() {
        btnUploadPhoto.setOnClickListener {
            photoPickerLauncher.launch("image/*")
        }

        btnMeasure.setOnClickListener {
            when {
                currentPhotoBitmap == null -> {
                    Toast.makeText(this,
                        getString(R.string.error_upload_first),
                        Toast.LENGTH_SHORT).show()
                }
                spinnerCropType.selectedItemPosition == 0 -> {
                    Toast.makeText(this,
                        getString(R.string.error_select_crop),
                        Toast.LENGTH_SHORT).show()
                }
                else -> measureLeafArea()
            }
        }

        btnNextLeaf.setOnClickListener {
            if (currentLeafAreaCm2 <= 0) {
                Toast.makeText(this,
                    getString(R.string.error_measure_first),
                    Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            totalPlantAreaCm2 += currentLeafAreaCm2
            leafCount++
            tvTally.text = getString(
                R.string.tally_format,
                String.format(Locale.US, "%.2f", totalPlantAreaCm2),
                leafCount
            )
            currentLeafAreaCm2 = 0.0
            resetForNextLeaf()
            Toast.makeText(this,
                getString(R.string.toast_leaf_saved),
                Toast.LENGTH_SHORT).show()
        }

        btnSavePlant.setOnClickListener {
            if (leafCount == 0) {
                Toast.makeText(this,
                    getString(R.string.error_no_data),
                    Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            saveDataToCsv()
            resetForNextPlant()
        }
    }

    private fun handlePhotoSelected(uri: Uri) {
        try {
            val inputStream: InputStream? = contentResolver.openInputStream(uri)
            val bitmap = BitmapFactory.decodeStream(inputStream)
            inputStream?.close()

            if (bitmap == null) {
                Toast.makeText(this,
                    getString(R.string.error_photo_load_failed),
                    Toast.LENGTH_SHORT).show()
                return
            }

            currentPhotoBitmap = bitmap
            layoutPlaceholder.visibility = View.GONE
            ivPhotoPreview.visibility = View.VISIBLE
            ivPhotoPreview.setImageBitmap(bitmap)
            ivOverlay.visibility = View.GONE
            tvCoinStatus.visibility = View.GONE
            layoutResult.visibility = View.GONE
            coinDetected = false
            pixelsPerMm = 0.0

            Toast.makeText(this,
                getString(R.string.toast_photo_loaded),
                Toast.LENGTH_SHORT).show()

        } catch (e: Exception) {
            Toast.makeText(this,
                getString(R.string.error_photo_load_failed),
                Toast.LENGTH_SHORT).show()
            e.printStackTrace()
        }
    }

    private fun measureLeafArea() {
        val bitmap = currentPhotoBitmap ?: return
        btnMeasure.isEnabled = false
        btnMeasure.text = getString(R.string.btn_measuring)

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val srcMat = Mat()
                Utils.bitmapToMat(bitmap, srcMat)

                Log.d(TAG, "Bitmap: ${bitmap.width}x${bitmap.height} config=${bitmap.config}")
                Log.d(TAG, "srcMat: ${srcMat.rows()}x${srcMat.cols()} channels=${srcMat.channels()}")

                val coinRadiusPx = detectCoin(srcMat)
                Log.d(TAG, "Coin radius px: $coinRadiusPx")

                if (coinRadiusPx <= 0) {
                    withContext(Dispatchers.Main) {
                        btnMeasure.isEnabled = true
                        btnMeasure.text = getString(R.string.btn_measure)
                        showCoinNotDetectedError()
                    }
                    srcMat.release()
                    return@launch
                }

                pixelsPerMm = (coinRadiusPx * 2.0) / coinRealDiameterMm
                coinDetected = true
                Log.d(TAG, "pixelsPerMm: $pixelsPerMm")

                // Convert BGRA to RGB then to HSV
                val rgbMat = Mat()
                Imgproc.cvtColor(srcMat, rgbMat, Imgproc.COLOR_BGRA2RGB)

                val hsvMat = Mat()
                Imgproc.cvtColor(rgbMat, hsvMat, Imgproc.COLOR_RGB2HSV)

                // Build combined mask from all HSV ranges
                // This covers green, yellow-green, yellow and brown
                val combinedMask = Mat.zeros(hsvMat.rows(), hsvMat.cols(), CvType.CV_8UC1)
                val tempMask = Mat()

                for ((lower, upper) in HSV_RANGES) {
                    Core.inRange(hsvMat, lower, upper, tempMask)
                    Core.bitwise_or(combinedMask, tempMask, combinedMask)
                }
                tempMask.release()

                // Morphological operations to clean up the mask
                // Removes small noise pixels and fills small holes in leaf area
                val kernel = Imgproc.getStructuringElement(
                    Imgproc.MORPH_ELLIPSE, Size(5.0, 5.0)
                )
                Imgproc.morphologyEx(combinedMask, combinedMask, Imgproc.MORPH_CLOSE, kernel)
                Imgproc.morphologyEx(combinedMask, combinedMask, Imgproc.MORPH_OPEN, kernel)
                kernel.release()

                val leafPixelCount = Core.countNonZero(combinedMask)
                Log.d(TAG, "Leaf pixel count: $leafPixelCount")
                Log.d(TAG, "Total pixels: ${combinedMask.rows() * combinedMask.cols()}")

                // Find and draw contours
                val contourMat = Mat.zeros(srcMat.rows(), srcMat.cols(), CvType.CV_8UC3)
                val contours = mutableListOf<MatOfPoint>()
                val hierarchy = Mat()

                Imgproc.findContours(
                    combinedMask, contours, hierarchy,
                    Imgproc.RETR_EXTERNAL,
                    Imgproc.CHAIN_APPROX_SIMPLE
                )

                Log.d(TAG, "Total contours: ${contours.size}")

                val significantContours = contours.filter { contour ->
                    Imgproc.contourArea(contour) > 500.0
                }

                Log.d(TAG, "Significant contours: ${significantContours.size}")

                Imgproc.drawContours(
                    contourMat, significantContours, -1,
                    Scalar(255.0, 255.0, 0.0), 3
                )

                // Calculate real-world area using coin scale
                val totalAreaMm2 = leafPixelCount.toDouble() / (pixelsPerMm * pixelsPerMm)
                val totalAreaCm2 = totalAreaMm2 / 100.0

                Log.d(TAG, "totalAreaCm2: $totalAreaCm2")

                val overlayBitmap = createOverlayBitmap(bitmap, combinedMask, contourMat)

                srcMat.release()
                rgbMat.release()
                hsvMat.release()
                combinedMask.release()
                contourMat.release()
                hierarchy.release()
                contours.forEach { it.release() }
                significantContours.forEach { it.release() }

                withContext(Dispatchers.Main) {
                    currentLeafAreaCm2 = totalAreaCm2
                    ivOverlay.visibility = View.VISIBLE
                    ivOverlay.setImageBitmap(overlayBitmap)
                    tvCoinStatus.visibility = View.VISIBLE
                    layoutResult.visibility = View.VISIBLE
                    tvLeafAreaResult.text = getString(
                        R.string.result_area_format,
                        String.format(Locale.US, "%.2f", totalAreaCm2)
                    )
                    tvPixelCount.text = getString(
                        R.string.result_pixel_format,
                        leafPixelCount
                    )
                    btnMeasure.isEnabled = true
                    btnMeasure.text = getString(R.string.btn_measure)
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.toast_measurement_done,
                            String.format(Locale.US, "%.2f", totalAreaCm2)),
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                e.printStackTrace()
                Log.e(TAG, "Error in measureLeafArea: ${e.message}")
                withContext(Dispatchers.Main) {
                    btnMeasure.isEnabled = true
                    btnMeasure.text = getString(R.string.btn_measure)
                    Toast.makeText(this@MainActivity,
                        getString(R.string.error_measurement_failed),
                        Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun detectCoin(srcMat: Mat): Double {
        val grayMat = Mat()
        val blurMat = Mat()
        return try {
            Imgproc.cvtColor(srcMat, grayMat, Imgproc.COLOR_BGRA2GRAY)
            Imgproc.GaussianBlur(grayMat, blurMat, Size(9.0, 9.0), 2.0, 2.0)
            val circles = Mat()
            Imgproc.HoughCircles(
                blurMat, circles,
                Imgproc.HOUGH_GRADIENT,
                1.0,
                srcMat.rows() / 8.0,
                100.0,
                30.0,
                srcMat.rows() / 20,
                srcMat.rows() / 4
            )
            if (circles.cols() == 0) {
                circles.release()
                return -1.0
            }
            val coinData = circles.get(0, 0)
            val radius = coinData[2].toDouble()
            Log.d(TAG, "Detected circle radius: $radius px")
            circles.release()
            radius
        } finally {
            grayMat.release()
            blurMat.release()
        }
    }

    private fun createOverlayBitmap(
        original: Bitmap,
        mask: Mat,
        contourMat: Mat
    ): Bitmap {
        val maskBitmap = createBitmap(mask.cols(), mask.rows(), Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(mask, maskBitmap)

        val contourBitmap = createBitmap(
            contourMat.cols(), contourMat.rows(), Bitmap.Config.ARGB_8888
        )
        Utils.matToBitmap(contourMat, contourBitmap)

        val overlayBitmap = original.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(overlayBitmap)

        val greenPaint = Paint().apply { color = Color.argb(100, 0, 255, 0) }
        canvas.drawBitmap(maskBitmap, 0f, 0f, greenPaint)

        val contourPaint = Paint().apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_OVER)
        }
        canvas.drawBitmap(contourBitmap, 0f, 0f, contourPaint)

        return overlayBitmap
    }

    private fun showCoinNotDetectedError() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.dialog_coin_not_found_title))
            .setMessage(getString(R.string.dialog_coin_not_found_message))
            .setPositiveButton(getString(R.string.dialog_retake)) { dialog, _ ->
                dialog.dismiss()
                photoPickerLauncher.launch("image/*")
            }
            .setNegativeButton(getString(R.string.dialog_cancel)) { dialog, _ ->
                dialog.dismiss()
            }
            .show()
    }

    private fun resetForNextLeaf() {
        currentPhotoBitmap = null
        currentLeafAreaCm2 = 0.0
        coinDetected = false
        pixelsPerMm = 0.0
        layoutPlaceholder.visibility = View.VISIBLE
        ivPhotoPreview.visibility = View.GONE
        ivOverlay.visibility = View.GONE
        tvCoinStatus.visibility = View.GONE
        layoutResult.visibility = View.GONE
    }

    private fun resetForNextPlant() {
        resetForNextLeaf()
        totalPlantAreaCm2 = 0.0
        leafCount = 0
        tvTally.text = getString(R.string.total_area_default)
    }

    private fun saveDataToCsv() {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val cropType = spinnerCropType.selectedItem.toString()
        val csvRow =
            "$timestamp,$cropType,$leafCount," +
                    "${String.format(Locale.US, "%.2f", totalPlantAreaCm2)}\n"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveDataToCsvMediaStore(csvRow)
        } else {
            saveDataToCsvLegacy(csvRow)
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun saveDataToCsvMediaStore(csvRow: String) {
        try {
            val contentValues = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, CSV_FILE_NAME)
                put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val resolver = contentResolver
            val collection = MediaStore.Downloads
                .getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val existingUri = resolver.query(
                collection,
                arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME} = ?",
                arrayOf(CSV_FILE_NAME),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    ContentUris.withAppendedId(collection, id)
                } else null
            }
            if (existingUri != null) {
                resolver.openOutputStream(existingUri, "wa")?.use { outputStream ->
                    outputStream.write(csvRow.toByteArray())
                }
            } else {
                resolver.insert(collection, contentValues)?.let { newUri ->
                    resolver.openOutputStream(newUri)?.use { outputStream ->
                        outputStream.write(CSV_HEADER.toByteArray())
                        outputStream.write(csvRow.toByteArray())
                    }
                }
            }
            Toast.makeText(this,
                getString(R.string.toast_saved),
                Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this,
                getString(R.string.error_save_failed),
                Toast.LENGTH_LONG).show()
            e.printStackTrace()
        }
    }

    private fun saveDataToCsvLegacy(csvRow: String) {
        if (ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE),
                storagePermissionCode
            )
            return
        }
        try {
            val downloadsDir =
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val file = File(downloadsDir, CSV_FILE_NAME)
            val isNewFile = !file.exists()
            val writer = FileWriter(file, true)
            if (isNewFile) writer.append(CSV_HEADER)
            writer.append(csvRow)
            writer.flush()
            writer.close()
            Toast.makeText(this,
                getString(R.string.toast_saved),
                Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this,
                getString(R.string.error_save_failed),
                Toast.LENGTH_LONG).show()
            e.printStackTrace()
        }
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (ContextCompat.checkSelfPermission(
                    this, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    storagePermissionCode
                )
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == storagePermissionCode
            && grantResults.isNotEmpty()
            && grantResults[0] != PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(this,
                getString(R.string.error_storage_permission),
                Toast.LENGTH_LONG).show()
        }
    }
}