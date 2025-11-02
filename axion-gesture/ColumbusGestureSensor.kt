package com.axion.axgolive.util

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log

/**
 * Columbus 기반 Gesture Sensor (TapTap 방식)
 *
 * TapTap의 센서 데이터 처리 파이프라인을 사용:
 * 1. Resample (균일한 2.5ms 간격으로 리샘플링)
 * 2. Slope (미분 계산)
 * 3. Lowpass Filter (고주파 노이즈 제거)
 * 4. Highpass Filter (DC offset 제거)
 * 5. Peak Detection (Z축 기준 피크 감지)
 * 6. Feature Vector 구성 (축별 그룹화, 50 samples/axis)
 * 7. Gyro Scaling (자이로 데이터 10배 스케일링)
 * 8. Model Inference
 */
class ColumbusGestureSensor(
    private val context: Context,
    private val onGestureDetected: (Boolean) -> Unit,  // true: double tap, false: triple tap
    deviceModel: DeviceModel = DeviceModel.AUTO
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyroscope = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val classifier = TapTapClassifier(context, deviceModel)

    // ===== TapTap 파이프라인 컴포넌트 =====

    // 동기화 및 상태
    private var syncTime = 0L
    private var gotAcc = false
    private var gotGyro = false

    // 리샘플링 객체 (균일한 2.5ms 간격)
    private val resampleAcc = Resample3C()
    private val resampleGyro = Resample3C()

    // 미분 계산
    private val slopeAcc = Slope3C()
    private val slopeGyro = Slope3C()

    // 저주파 필터 (ML 모드: para = 1.0 - 최소 필터링)
    private val lowpassAcc = Lowpass3C()
    private val lowpassGyro = Lowpass3C()

    // 고주파 필터 (ML 모드: para = 0.05 - DC offset 제거)
    private val highpassAcc = Highpass3C()
    private val highpassGyro = Highpass3C()

    // Key 신호 (Z축) 전용 필터
    private val lowpassKey = Lowpass1C()
    private val highpassKey = Highpass1C()

    // 피크 감지기
    private val peakDetector = PeakDetector()

    // 버퍼: 축별로 분리 (64 samples/axis at 2.5ms = 160ms window)
    private val xsAcc = ArrayDeque<Float>()
    private val ysAcc = ArrayDeque<Float>()
    private val zsAcc = ArrayDeque<Float>()
    private val xsGyro = ArrayDeque<Float>()
    private val ysGyro = ArrayDeque<Float>()
    private val zsGyro = ArrayDeque<Float>()

    // Feature Vector (300 floats = 50 samples × 6 axes)
    private var featureVector = ArrayList<Float>(300)
    private val sizeFeatureWindow = 50  // 50 samples/axis
    private val sizeWindowNs = 160000000L  // 160ms buffer window

    // 피크 정렬
    private var wasPeakApproaching = false
    private val frameAlignPeak = 16  // 피크 정렬 프레임

    // 센서 샘플링 간격
    private val samplingIntervalNs = 2500000L  // 2.5ms

    // 민감도 및 탭 감지
    private var sensitivity = 0.5f
    private var lastTapTime = 0L
    private var tapCount = 0
    private val tapWindow = 500L

    private val dataLock = Any()

    init {
        // Feature Vector 초기화 (300개 0으로)
        for (i in 0 until 300) {
            featureVector.add(0f)
        }

        // 필터 파라미터 설정 (ML 모드)
        lowpassAcc.setPara(1.0f)        // 최소 필터링
        lowpassGyro.setPara(1.0f)
        highpassAcc.setPara(0.05f)      // 강력한 DC offset 제거
        highpassGyro.setPara(0.05f)
        lowpassKey.setPara(1.0f)
        highpassKey.setPara(0.05f)

        // 피크 감지기 설정
        peakDetector.setMinNoiseTolerate(0.02f)
        peakDetector.setWindowSize(8)

        Log.d(TAG, "Initialized with TapTap pipeline")
    }

    fun start() {
        Log.d(TAG, "Starting sensor monitoring")

        // 가속도계 등록
        sensorManager.registerListener(
            this,
            accelerometer,
            SensorManager.SENSOR_DELAY_GAME
        )

        // 자이로스코프 등록
        gyroscope?.let {
            sensorManager.registerListener(
                this,
                it,
                SensorManager.SENSOR_DELAY_GAME
            )
        } ?: Log.w(TAG, "Gyroscope not available!")
    }

    fun stop() {
        Log.d(TAG, "Stopping sensor monitoring")
        sensorManager.unregisterListener(this)
        classifier.close()
    }

    fun setSensitivity(value: Float) {
        sensitivity = value.coerceIn(0f, 1f)
        Log.d(TAG, "Sensitivity set to: $sensitivity")
    }

    // ===== SensorEventListener 구현 =====

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return

        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        val timestamp = event.timestamp

        synchronized(dataLock) {
            when (event.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> {
                    updateSensorData(1, x, y, z, timestamp)
                }
                Sensor.TYPE_GYROSCOPE -> {
                    updateSensorData(4, x, y, z, timestamp)
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        Log.d(TAG, "Sensor accuracy changed: ${sensor?.name}, accuracy: $accuracy")
    }

    // ===== TapTap 전처리 파이프라인 =====

    /**
     * 센서 데이터 업데이트 (TapRT.updateML 방식)
     */
    private fun updateSensorData(type: Int, x: Float, y: Float, z: Float, timestamp: Long) {
        // 센서 타입별 초기화
        when (type) {
            1 -> {  // Accelerometer
                gotAcc = true
                if (syncTime == 0L) {
                    resampleAcc.init(x, y, z, timestamp, samplingIntervalNs)
                }
                if (!gotGyro) return
            }
            4 -> {  // Gyroscope
                gotGyro = true
                if (syncTime == 0L) {
                    resampleGyro.init(x, y, z, timestamp, samplingIntervalNs)
                }
                if (!gotAcc) return
            }
        }

        // 동기화 타임스탬프 설정 (최초 1회)
        if (syncTime == 0L) {
            syncTime = timestamp
            resampleAcc.setSyncTime(timestamp)
            resampleGyro.setSyncTime(syncTime)
            slopeAcc.init(resampleAcc.results.point)
            slopeGyro.init(resampleGyro.results.point)
            lowpassAcc.init(Point3f(0f, 0f, 0f))
            lowpassGyro.init(Point3f(0f, 0f, 0f))
            highpassAcc.init(Point3f(0f, 0f, 0f))
            highpassGyro.init(Point3f(0f, 0f, 0f))
            lowpassKey.init(0f)
            highpassKey.init(0f)
            return
        }

        // 리샘플링 및 전처리 파이프라인
        when (type) {
            1 -> {
                while (resampleAcc.update(x, y, z, timestamp)) {
                    processAccelerometer()
                }
            }
            4 -> {
                while (resampleGyro.update(x, y, z, timestamp)) {
                    processGyroscope()
                }
            }
        }

        // 탭 인식 실행
        recognizeTap()
    }

    /**
     * 가속도계 데이터 전처리
     * TapRT.processAccAndKeySignal() 방식
     */
    private fun processAccelerometer() {
        // 1. 리샘플링된 데이터 가져오기
        val resamplePoint = resampleAcc.results.point

        // 2. 리샘플 간격 계산 (스케일링 팩터)
        val resampleInterval = 2500000.0f / resampleAcc.getInterval()

        // 3. 미분 계산
        val slopeAcc = slopeAcc.update(resamplePoint, resampleInterval)

        // 4. 저주파 필터 (노이즈 제거)
        val lowpassAcc = lowpassAcc.update(slopeAcc)

        // 5. 고주파 필터 (DC offset 제거)
        val highpassAcc = highpassAcc.update(lowpassAcc)

        // 6. 버퍼에 추가 (축별로 분리)
        xsAcc.add(highpassAcc.x)
        ysAcc.add(highpassAcc.y)
        zsAcc.add(highpassAcc.z)

        // 7. 버퍼 크기 유지 (64 samples)
        val interval = resampleAcc.getInterval()
        val sizeWindow = (sizeWindowNs / interval).toInt()
        while (xsAcc.size > sizeWindow) {
            xsAcc.removeFirst()
            ysAcc.removeFirst()
            zsAcc.removeFirst()
        }

        // 8. Key 신호 (Z축) 처리 및 피크 감지
        val lowpassKey = lowpassKey.update(slopeAcc.z)
        val highpassKey = highpassKey.update(lowpassKey)
        peakDetector.update(highpassKey)
    }

    /**
     * 자이로스코프 데이터 전처리
     * TapRT.processGyro() 방식
     */
    private fun processGyroscope() {
        // 1. 리샘플링된 데이터 가져오기
        val resamplePoint = resampleGyro.results.point

        // 2. 리샘플 간격 계산
        val resampleInterval = 2500000.0f / resampleGyro.getInterval()

        // 3. 미분 계산
        val slopeGyro = slopeGyro.update(resamplePoint, resampleInterval)

        // 4. 저주파 필터
        val lowpassGyro = lowpassGyro.update(slopeGyro)

        // 5. 고주파 필터
        val highpassGyro = highpassGyro.update(lowpassGyro)

        // 6. 버퍼에 추가
        xsGyro.add(highpassGyro.x)
        ysGyro.add(highpassGyro.y)
        zsGyro.add(highpassGyro.z)

        // 7. 버퍼 크기 유지
        val interval = resampleGyro.getInterval()
        val sizeWindow = (sizeWindowNs / interval).toInt()
        while (xsGyro.size > sizeWindow) {
            xsGyro.removeFirst()
            ysGyro.removeFirst()
            zsGyro.removeFirst()
        }
    }

    /**
     * 피크 정렬 및 탭 인식
     * TapRT.recognizeTapML() 방식
     */
    private fun recognizeTap() {
        // 1. 리샘플 간격 계산
        val resampleInterval = resampleAcc.getInterval()
        val resampleT = ((resampleAcc.results.t - resampleGyro.results.t) / resampleInterval).toInt()

        // 2. 피크 위치 가져오기
        val majorPeakId = peakDetector.getIdMajorPeak()

        // 3. 피크 접근 플래그 설정
        if (majorPeakId > frameAlignPeak) {
            wasPeakApproaching = true
        }

        // 4. 피크 정렬 (피크 기준 -6 offset)
        val adjustedMajorPeakId = majorPeakId - 6
        val adjustedT = adjustedMajorPeakId - resampleT
        val zAccSize = zsAcc.size

        // 5. 조건 검사: 충분한 데이터 + 피크 통과
        if (adjustedMajorPeakId >= 0 &&
            adjustedT >= 0 &&
            adjustedMajorPeakId + sizeFeatureWindow < zAccSize &&
            sizeFeatureWindow + adjustedT < zAccSize &&
            wasPeakApproaching &&
            majorPeakId <= frameAlignPeak) {

            wasPeakApproaching = false

            // 6. Feature Vector 구성 (축별 그룹화)
            // [0-49]:       acc_x
            // [50-99]:      acc_y
            // [100-149]:    acc_z
            // [150-199]:    gyro_x
            // [200-249]:    gyro_y
            // [250-299]:    gyro_z
            addToFeatureVector(xsAcc, adjustedMajorPeakId, 0)
            addToFeatureVector(ysAcc, adjustedMajorPeakId, sizeFeatureWindow)
            addToFeatureVector(zsAcc, adjustedMajorPeakId, sizeFeatureWindow * 2)
            addToFeatureVector(xsGyro, adjustedT, sizeFeatureWindow * 3)
            addToFeatureVector(ysGyro, adjustedT, sizeFeatureWindow * 4)
            addToFeatureVector(zsGyro, adjustedT, sizeFeatureWindow * 5)

            // 7. 자이로 스케일링 (10배)
            scaleGyroData(featureVector, 10.0f)

            // 8. 모델 추론
            processBuffer()
        }
    }

    /**
     * Feature Vector에 버퍼 데이터 추가
     * TapRT.addToFeatureVector() 방식
     */
    private fun addToFeatureVector(
        vector: ArrayDeque<Float>,
        startOffset: Int,
        featureStartIndex: Int
    ) {
        val iterator = vector.iterator()
        var index = 0
        var featureIndex = featureStartIndex

        while (iterator.hasNext()) {
            val value = iterator.next()

            // startOffset 이후부터 sizeFeatureWindow(50)개 샘플 추출
            if (index >= startOffset && index < startOffset + sizeFeatureWindow) {
                if (featureIndex < featureVector.size) {
                    featureVector[featureIndex] = value
                    featureIndex++
                }
            }

            // 필요한 샘플 수집 완료
            if (index >= startOffset + sizeFeatureWindow) {
                return
            }

            index++
        }
    }

    /**
     * 자이로 데이터 스케일링
     * EventIMURT.scaleGyroData() 방식
     */
    private fun scaleGyroData(data: ArrayList<Float>, scale: Float) {
        // 후반부 150-299 (자이로 데이터)만 스케일링
        for (i in data.size / 2 until data.size) {
            data[i] = data[i] * scale
        }
    }

    /**
     * 버퍼 처리 및 모델 추론
     */
    private fun processBuffer() {
        try {
            // Feature Vector를 FloatArray로 변환하여 분류
            val result = classifier.classify(featureVector.toFloatArray())

            // 민감도에 따른 임계값 조정
            val threshold = 0.5f - (sensitivity * 0.2f)  // 0.3 ~ 0.5

            if (result.tapProbability >= threshold) {
                Log.d(TAG,
                    "Tap detected! Probability: ${result.tapProbability}, " +
                    "All classes: ${result.probabilities.contentToString()}")
                onTapDetected()
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error processing buffer", e)
        }
    }

    /**
     * 탭 감지 처리
     */
    private fun onTapDetected() {
        val currentTime = System.currentTimeMillis()

        if (currentTime - lastTapTime < tapWindow) {
            tapCount++

            when (tapCount) {
                1 -> {
                    // 더블 탭
                    Log.i(TAG, "Double Tap detected!")
                    onGestureDetected(true)
                    tapCount = 0
                }
                2 -> {
                    // 트리플 탭
                    Log.i(TAG, "Triple Tap detected!")
                    onGestureDetected(false)
                    tapCount = 0
                }
            }
        } else {
            tapCount = 0
        }

        lastTapTime = currentTime
    }

    /**
     * 리셋 (디버깅용)
     */
    fun reset() {
        synchronized(dataLock) {
            syncTime = 0L
            gotAcc = false
            gotGyro = false
            xsAcc.clear()
            ysAcc.clear()
            zsAcc.clear()
            xsGyro.clear()
            ysGyro.clear()
            zsGyro.clear()
            wasPeakApproaching = false

            // Feature Vector 초기화
            for (i in 0 until 300) {
                featureVector[i] = 0f
            }

            Log.d(TAG, "Sensor pipeline reset")
        }
    }

    companion object {
        private const val TAG = "ColumbusGestureSensor"
    }
}
