package com.axion.axgolive.util

import android.content.Context
import android.os.Build
import android.util.Log
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * TapTap Classifier
 *
 * 입력 형식:
 * - 300 floats (50 samples × 6 axes)
 * - 축별 그룹화: [50 ax][50 ay][50 az][50 gx*10][50 gy*10][50 gz*10]
 * - 전처리 완료: Resample → Slope → Lowpass → Highpass → Gyro Scaling
 */
class TapTapClassifier(
    private val context: Context,
    deviceModel: DeviceModel = DeviceModel.AUTO
) {

    private var interpreter: Interpreter? = null

    private val totalInputSize = 300  // 50 샘플 × 6 채널
    private val numClasses = 7

    private val inputBuffer = ByteBuffer.allocateDirect(totalInputSize * 4).apply {
        order(ByteOrder.nativeOrder())
    }

    private val outputBuffer = ByteBuffer.allocateDirect(numClasses * 4).apply {
        order(ByteOrder.nativeOrder())
    }

    private val classifyLock = Any()

    init {
        loadModel(deviceModel)
    }

    private fun loadModel(deviceModel: DeviceModel) {
        try {
            val modelPath = getModelPath(deviceModel)
            Log.d(TAG, "Loading model: $modelPath")

            val modelFile = loadModelFile(context.assets, modelPath)

            val options = Interpreter.Options().apply {
                setNumThreads(4)
                setUseNNAPI(false)
            }

            interpreter = Interpreter(modelFile, options)
            interpreter?.allocateTensors()

            logModelInfo()
            Log.d(TAG, "Model loaded successfully")

        } catch (e: Exception) {
            Log.e(TAG, "Failed to load model", e)
            e.printStackTrace()
        }
    }

    private fun logModelInfo() {
        interpreter?.let { interp ->
            try {
                val inputTensor = interp.getInputTensor(0)
                Log.d(TAG, "=== INPUT TENSOR ===")
                Log.d(TAG, "Name: ${inputTensor.name()}")
                Log.d(TAG, "Shape: ${inputTensor.shape().contentToString()}")
                Log.d(TAG, "Data Type: ${inputTensor.dataType()}")
                Log.d(TAG, "Num Bytes: ${inputTensor.numBytes()}")

                val outputTensor = interp.getOutputTensor(0)
                Log.d(TAG, "=== OUTPUT TENSOR ===")
                Log.d(TAG, "Name: ${outputTensor.name()}")
                Log.d(TAG, "Shape: ${outputTensor.shape().contentToString()}")
                Log.d(TAG, "Data Type: ${outputTensor.dataType()}")
                Log.d(TAG, "Num Bytes: ${outputTensor.numBytes()}")

            } catch (e: Exception) {
                Log.e(TAG, "Error logging model info", e)
            }
        }
    }

    private fun getModelPath(deviceModel: DeviceModel): String {
        val androidVersion = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            "12"
        } else {
            "11"
        }

        val modelName = when (deviceModel) {
            DeviceModel.AUTO -> selectModelByScreenSize()
            DeviceModel.REDFIN -> "tap7cls_redfin.tflite"
            DeviceModel.FLAME -> "tap7cls_flame.tflite"
            DeviceModel.PIXEL4 -> "tap7cls_pixel4.tflite"
            DeviceModel.BRAMBLE -> "tap7cls_bramble.tflite"
            DeviceModel.CROSSHATCH -> "tap7cls_crosshatch.tflite"
            DeviceModel.PIXEL3XL -> "tap7cls_pixel3xl.tflite"
            DeviceModel.CORAL -> "tap7cls_coral.tflite"
            DeviceModel.PIXEL4XL -> "tap7cls_pixel4xl.tflite"
        }

        return "columbus/$androidVersion/$modelName"
    }

    private fun selectModelByScreenSize(): String {
        val displayMetrics = context.resources.displayMetrics
        val heightInches = displayMetrics.heightPixels / displayMetrics.ydpi

        Log.d(TAG, "Screen height: $heightInches inches")

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            when {
                heightInches < 5.85f -> "tap7cls_redfin.tflite"
                heightInches < 6.0f -> "tap7cls_flame.tflite"
                heightInches < 6.15f -> "tap7cls_bramble.tflite"
                heightInches < 6.25f -> "tap7cls_crosshatch.tflite"
                else -> "tap7cls_coral.tflite"
            }
        } else {
            when {
                heightInches < 6.0f -> "tap7cls_pixel4.tflite"
                heightInches < 6.25f -> "tap7cls_pixel3xl.tflite"
                else -> "tap7cls_pixel4xl.tflite"
            }
        }
    }

    private fun loadModelFile(
        assetManager: android.content.res.AssetManager,
        modelPath: String
    ): MappedByteBuffer {
        val fileDescriptor = assetManager.openFd(modelPath)
        val inputStream = FileInputStream(fileDescriptor.fileDescriptor)
        val fileChannel = inputStream.channel
        val startOffset = fileDescriptor.startOffset
        val declaredLength = fileDescriptor.declaredLength
        return fileChannel.map(FileChannel.MapMode.READ_ONLY, startOffset, declaredLength)
    }

    /**
     * 센서 데이터 분류
     *
     * @param sensorData 전처리된 센서 데이터 (300 floats)
     *   - [0-49]:       acc_x (highpass filtered)
     *   - [50-99]:      acc_y (highpass filtered)
     *   - [100-149]:    acc_z (highpass filtered)
     *   - [150-199]:    gyro_x (highpass filtered, scaled by 10)
     *   - [200-249]:    gyro_y (highpass filtered, scaled by 10)
     *   - [250-299]:    gyro_z (highpass filtered, scaled by 10)
     *
     * @return TapResult - 7개 클래스 확률 및 탭 확률
     */
    fun classify(sensorData: FloatArray): TapResult {
        val interp = interpreter ?: return TapResult.EMPTY

        if (sensorData.size != totalInputSize) {
            Log.e(TAG, "❌ Invalid input size: ${sensorData.size}, expected: $totalInputSize")
            Log.e(TAG, "Expected format: [50 ax][50 ay][50 az][50 gx*10][50 gy*10][50 gz*10]")
            return TapResult.EMPTY
        }

        synchronized(classifyLock) {
            return try {
                // 입력 버퍼 준비
                inputBuffer.rewind()
                for (value in sensorData) {
                    inputBuffer.putFloat(value)
                }

                // 출력 버퍼 준비
                outputBuffer.rewind()

                // 추론 실행
                interp.run(inputBuffer, outputBuffer)

                // 결과 읽기
                outputBuffer.rewind()
                val probabilities = FloatArray(numClasses) {
                    outputBuffer.float
                }

                // 클래스 4, 5, 6의 확률 합으로 탭 판단
                val tapProbability = probabilities[4] + probabilities[5] + probabilities[6]

                Log.v(TAG, "All classes: ${probabilities.contentToString()}")
                Log.v(TAG, "Tap probability: $tapProbability")

                TapResult(
                    probabilities = probabilities,
                    tapProbability = tapProbability,
                    isTap = tapProbability > 0.5f
                )

            } catch (e: Exception) {
                Log.e(TAG, "Classification error", e)
                e.printStackTrace()
                TapResult.EMPTY
            }
        }
    }

    fun close() {
        synchronized(classifyLock) {
            try {
                interpreter?.close()
                interpreter = null
                Log.d(TAG, "Classifier closed")
            } catch (e: Exception) {
                Log.e(TAG, "Error closing classifier", e)
            }
        }
    }

    companion object {
        private const val TAG = "TapTapClassifier"
    }
}
