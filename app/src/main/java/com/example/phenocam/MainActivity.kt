package com.example.phenocam

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.*
import android.media.Image
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.lifecycle.lifecycleScope
import com.google.ar.sceneform.ux.ArFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencv.android.OpenCVLoader
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : AppCompatActivity() {

    private lateinit var arFragment: ArFragment
    private lateinit var overlayMask: ImageView
    private lateinit var tvTally: TextView
    private lateinit var colorSwatch: View

    private var totalPlantAreaCm2 = 0.0
    private var currentLeafAreaCm2 = 0.0
    private var leafCount = 0

    private var isSamplingMode = false

    private var sampledLowerHsv = Scalar(35.0, 50.0, 50.0)
    private var sampledUpperHsv = Scalar(85.0, 255.0, 255.0)

    private val storagePermissionCode = 100

    companion object {
        // FIX 2 & 3: Single source of truth for CSV header —
        // eliminates redundant local variables in both save functions
        private const val CSV_HEADER = "Timestamp,Leaf_Count,Total_Area_cm2\n"
        private const val CSV_FILE_NAME = "PhenoCam_Data.csv"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        if (!OpenCVLoader.initLocal()) {
            Toast.makeText(this, "OpenCV Initialization Failed", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        requestStoragePermission()

        arFragment = supportFragmentManager.findFragmentById(R.id.ux_fragment) as ArFragment
        overlayMask = findViewById(R.id.overlay_mask)
        tvTally = findViewById(R.id.tv_tally)
        colorSwatch = findViewById(R.id.color_swatch)

        val btnSampleColor = findViewById<Button>(R.id.btn_sample_color)
        val btnNextLeaf = findViewById<Button>(R.id.btn_next_leaf)
        val btnSavePlant = findViewById<Button>(R.id.btn_save_plant)

        btnSampleColor.setOnClickListener {
            isSamplingMode = !isSamplingMode
            if (isSamplingMode) {
                btnSampleColor.text = getString(R.string.btn_cancel_sample)
                Toast.makeText(this, "Tap the leaf to sample its color", Toast.LENGTH_SHORT).show()
            } else {
                btnSampleColor.text = getString(R.string.btn_sample_color)
            }
        }

        btnNextLeaf.setOnClickListener {
            if (currentLeafAreaCm2 > 0) {
                totalPlantAreaCm2 += currentLeafAreaCm2
                leafCount++
                tvTally.text = getString(
                    R.string.tally_format,
                    String.format(Locale.US, "%.2f", totalPlantAreaCm2),
                    leafCount
                )
                currentLeafAreaCm2 = 0.0
                Toast.makeText(this, "Saved! Ready for the next leaf.", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Tap a leaf to scan it first!", Toast.LENGTH_SHORT).show()
            }
        }

        btnSavePlant.setOnClickListener {
            if (leafCount == 0) {
                Toast.makeText(this, "No data to save!", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            saveDataToCsv()
            totalPlantAreaCm2 = 0.0
            currentLeafAreaCm2 = 0.0
            leafCount = 0
            tvTally.text = getString(R.string.total_area_default)
        }

        arFragment.setOnTapArPlaneListener { hitResult, _, _ ->
            val distanceMm = hitResult.distance * 1000.0
            val frame = arFragment.arSceneView.arFrame ?: return@setOnTapArPlaneListener
            val image = frame.acquireCameraImage()

            if (isSamplingMode) {
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        val hsvValues = sampleCenterPixelHsv(image)
                        image.close()

                        sampledLowerHsv = Scalar(
                            (hsvValues[0] - 15.0).coerceAtLeast(0.0),
                            (hsvValues[1] - 60.0).coerceAtLeast(0.0),
                            (hsvValues[2] - 60.0).coerceAtLeast(0.0)
                        )
                        sampledUpperHsv = Scalar(
                            (hsvValues[0] + 15.0).coerceAtMost(180.0),
                            (hsvValues[1] + 60.0).coerceAtMost(255.0),
                            (hsvValues[2] + 60.0).coerceAtMost(255.0)
                        )

                        val swatchColor = hsvToRgbColor(hsvValues)

                        withContext(Dispatchers.Main) {
                            colorSwatch.setBackgroundColor(swatchColor)
                            isSamplingMode = false
                            btnSampleColor.text = getString(R.string.btn_sample_color)
                            Toast.makeText(
                                this@MainActivity,
                                "Color sampled! HSV: (${hsvValues[0].toInt()}, " +
                                        "${hsvValues[1].toInt()}, ${hsvValues[2].toInt()})\n" +
                                        "Now tap the leaf to measure.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                        image.close()
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                this@MainActivity,
                                "Sampling failed",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            } else {
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        val greenPixelCount = countGreenPixels(image)

                        val intrinsics = frame.camera.imageIntrinsics
                        val fx = intrinsics.focalLength[0].toDouble()
                        val fy = intrinsics.focalLength[1].toDouble()

                        val singlePixelAreaMm2 = (distanceMm / fx) * (distanceMm / fy)
                        val totalAreaMm2 = greenPixelCount.toDouble() * singlePixelAreaMm2
                        val totalAreaCm2 = totalAreaMm2 / 100.0

                        withContext(Dispatchers.Main) {
                            image.close()
                            currentLeafAreaCm2 = totalAreaCm2
                            Toast.makeText(
                                this@MainActivity,
                                "Green pixels: $greenPixelCount\nLeaf area: ${
                                    String.format(Locale.US, "%.2f", totalAreaCm2)
                                } cm²",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    } catch (e: Exception) {
                        e.printStackTrace()
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                this@MainActivity,
                                "Processing failed",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    } finally {
                        image.close()
                    }
                }
            }
        }
    }

    private fun sampleCenterPixelHsv(image: Image): DoubleArray {
        val yBuffer = image.planes[0].buffer
        val uBuffer = image.planes[1].buffer
        val vBuffer = image.planes[2].buffer

        val ySize = yBuffer.remaining()
        val vSize = vBuffer.remaining()
        val uSize = uBuffer.remaining()

        val nv21 = ByteArray(ySize + vSize + uSize)
        yBuffer.get(nv21, 0, ySize)

        val vArray = ByteArray(vSize)
        val uArray = ByteArray(uSize)
        vBuffer.get(vArray)
        uBuffer.get(uArray)

        var idx = ySize
        for (i in 0 until vSize) {
            nv21[idx++] = vArray[i]
            if (i < uSize) nv21[idx++] = uArray[i]
        }

        val yuvMat = Mat(image.height + image.height / 2, image.width, CvType.CV_8UC1)
        yuvMat.put(0, 0, nv21)

        val rgbMat = Mat()
        val hsvMat = Mat()

        return try {
            Imgproc.cvtColor(yuvMat, rgbMat, Imgproc.COLOR_YUV2RGB_NV21, 3)
            Imgproc.cvtColor(rgbMat, hsvMat, Imgproc.COLOR_RGB2HSV)
            val centerRow = hsvMat.rows() / 2
            val centerCol = hsvMat.cols() / 2
            hsvMat.get(centerRow, centerCol) ?: doubleArrayOf(60.0, 120.0, 120.0)
        } finally {
            yuvMat.release()
            rgbMat.release()
            hsvMat.release()
        }
    }

    private fun hsvToRgbColor(hsv: DoubleArray): Int {
        val androidHsv = floatArrayOf(
            (hsv[0] * 2).toFloat(),
            (hsv[1] / 255).toFloat(),
            (hsv[2] / 255).toFloat()
        )
        return Color.HSVToColor(androidHsv)
    }

    private fun countGreenPixels(image: Image): Int {
        val yBuffer = image.planes[0].buffer
        val uBuffer = image.planes[1].buffer
        val vBuffer = image.planes[2].buffer

        val ySize = yBuffer.remaining()
        val vSize = vBuffer.remaining()
        val uSize = uBuffer.remaining()

        val nv21 = ByteArray(ySize + vSize + uSize)
        yBuffer.get(nv21, 0, ySize)

        val vArray = ByteArray(vSize)
        val uArray = ByteArray(uSize)
        vBuffer.get(vArray)
        uBuffer.get(uArray)

        var index = ySize
        for (i in 0 until vSize) {
            nv21[index++] = vArray[i]
            if (i < uSize) nv21[index++] = uArray[i]
        }

        val yuvMat = Mat(image.height + image.height / 2, image.width, CvType.CV_8UC1)
        yuvMat.put(0, 0, nv21)

        val rgbMat = Mat()
        val hsvMat = Mat()
        val mask = Mat()
        val contourMat = Mat.zeros(image.height, image.width, CvType.CV_8UC3)

        return try {
            Imgproc.cvtColor(yuvMat, rgbMat, Imgproc.COLOR_YUV2RGB_NV21, 3)
            Imgproc.cvtColor(rgbMat, hsvMat, Imgproc.COLOR_RGB2HSV)

            Core.inRange(hsvMat, sampledLowerHsv, sampledUpperHsv, mask)

            val contours = mutableListOf<MatOfPoint>()
            val hierarchy = Mat()
            Imgproc.findContours(
                mask,
                contours,
                hierarchy,
                Imgproc.RETR_EXTERNAL,
                Imgproc.CHAIN_APPROX_SIMPLE
            )

            val minContourArea = 500.0
            val significantContours = contours.filter { contour ->
                Imgproc.contourArea(contour) > minContourArea
            }

            Imgproc.drawContours(
                contourMat,
                significantContours,
                -1,
                Scalar(255.0, 255.0, 0.0),
                3
            )

            runOnUiThread { createMaskOverlay(mask, contourMat) }

            hierarchy.release()
            contours.forEach { it.release() }
            significantContours.forEach { it.release() }

            Core.countNonZero(mask)
        } finally {
            yuvMat.release()
            rgbMat.release()
            hsvMat.release()
            mask.release()
            contourMat.release()
        }
    }

    private fun createMaskOverlay(mask: Mat, contourMat: Mat) {
        if (mask.empty()) return

        val maskBitmap = createBitmap(mask.cols(), mask.rows(), Bitmap.Config.ARGB_8888)
        org.opencv.android.Utils.matToBitmap(mask, maskBitmap)

        val contourBitmap = createBitmap(
            contourMat.cols(), contourMat.rows(), Bitmap.Config.ARGB_8888
        )
        org.opencv.android.Utils.matToBitmap(contourMat, contourBitmap)

        val overlayBitmap = createBitmap(mask.cols(), mask.rows(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(overlayBitmap)

        val greenPaint = Paint().apply {
            color = Color.argb(100, 0, 255, 0)
        }
        canvas.drawBitmap(maskBitmap, 0f, 0f, greenPaint)

        val contourPaint = Paint().apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_OVER)
        }
        canvas.drawBitmap(contourBitmap, 0f, 0f, contourPaint)

        overlayMask.setImageBitmap(overlayBitmap)
    }

    private fun saveDataToCsv() {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val csvRow =
            "$timestamp,$leafCount,${String.format(Locale.US, "%.2f", totalPlantAreaCm2)}\n"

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
                        // FIX 2: Uses companion constant — no redundant local variable
                        outputStream.write(CSV_HEADER.toByteArray())
                        outputStream.write(csvRow.toByteArray())
                    }
                }
            }

            Toast.makeText(this, "Saved to Downloads folder!", Toast.LENGTH_LONG).show()

        } catch (e: Exception) {
            Toast.makeText(this, "Failed to write CSV!", Toast.LENGTH_LONG).show()
            e.printStackTrace()
        }
    }

    private fun saveDataToCsvLegacy(csvRow: String) {
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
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
            Toast.makeText(this, "Saved to Downloads folder!", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Failed to write CSV!", Toast.LENGTH_LONG).show()
            e.printStackTrace()
        }
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (ContextCompat.checkSelfPermission(
                    this, Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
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
            Toast.makeText(
                this,
                "Storage permission required to save CSV",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}