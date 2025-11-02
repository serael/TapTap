# TapTap 방식 센서 데이터 처리 - 변경 사항

## 📊 개요

기존 코드를 TapTap의 센서 데이터 처리 파이프라인으로 전면 수정했습니다.

---

## 🔴 주요 문제점 (이전 코드)

### 1. **데이터 구조 - 인터리브 방식**
```kotlin
// ❌ 이전 방식
sensorBuffer[index] = latestAccel[0]      // ax
sensorBuffer[index + 1] = latestAccel[1]  // ay
sensorBuffer[index + 2] = latestAccel[2]  // az
sensorBuffer[index + 3] = latestGyro[0]   // gx
sensorBuffer[index + 4] = latestGyro[1]   // gy
sensorBuffer[index + 5] = latestGyro[2]   // gz
// 반복: [ax,ay,az,gx,gy,gz, ax,ay,az,gx,gy,gz, ...]
```

**문제:** TapTap 모델은 축별 그룹화된 데이터를 기대함

### 2. **전처리 파이프라인 누락**
```kotlin
// ❌ 이전 방식
latestAccel[0] = event.values[0]  // Raw 데이터를 바로 버퍼에 저장
```

**문제:** 리샘플링, 필터링, 피크 정렬 없음

### 3. **피크 정렬 없음**
```kotlin
// ❌ 이전 방식
if (currentSample >= sampleCount) {
    processBuffer()  // 단순히 샘플이 다 차면 처리
}
```

**문제:** 탭 신호가 항상 랜덤한 위치에 있어 모델이 패턴 학습 불가

### 4. **자이로 스케일링 없음**
```kotlin
// ❌ 이전 방식
sensorBuffer[index + 3] = latestGyro[0]  // 스케일링 없음
```

**문제:** 가속도계와 자이로의 크기 불균형

---

## ✅ 해결 방법 (TapTap 방식)

### 1. **완전한 전처리 파이프라인**

```
Raw SensorEvent
  ↓
Resample3C (균일한 2.5ms 간격으로 리샘플링)
  ↓
Slope3C (미분 계산 - 변화율)
  ↓
Lowpass3C (고주파 노이즈 제거, para=1.0)
  ↓
Highpass3C (DC offset 제거, para=0.05)
  ↓
ArrayDeque 버퍼 (축별 분리, 64 samples)
  ↓
PeakDetector (Z축 기준 피크 감지)
  ↓
피크 정렬 (피크 - 6 offset)
  ↓
Feature Vector 구성 [50 ax][50 ay][50 az][50 gx][50 gy][50 gz]
  ↓
자이로 스케일링 (*10.0)
  ↓
모델 추론
```

### 2. **축별 그룹화 데이터 구조**

```kotlin
// ✅ TapTap 방식
featureVector[0-49]     = xsAcc[peak-6 : peak-6+50]     // 50 acc_x
featureVector[50-99]    = ysAcc[peak-6 : peak-6+50]     // 50 acc_y
featureVector[100-149]  = zsAcc[peak-6 : peak-6+50]     // 50 acc_z
featureVector[150-199]  = xsGyro[peak-6 : peak-6+50]    // 50 gyro_x
featureVector[200-249]  = ysGyro[peak-6 : peak-6+50]    // 50 gyro_y
featureVector[250-299]  = zsGyro[peak-6 : peak-6+50]    // 50 gyro_z

// 자이로 스케일링 (indices 150-299)
for (i in 150 until 300) {
    featureVector[i] *= 10.0f
}
```

### 3. **피크 정렬**

```kotlin
// ✅ TapTap 방식
val majorPeakId = peakDetector.getIdMajorPeak()
val adjustedPeakId = majorPeakId - 6

// 피크 중심으로 50개 샘플 추출
addToFeatureVector(xsAcc, adjustedPeakId, 0)
```

**효과:** 탭 신호가 항상 같은 위치(피크 중심)에 정렬됨

### 4. **자이로 스케일링**

```kotlin
// ✅ TapTap 방식
private fun scaleGyroData(data: ArrayList<Float>, scale: Float) {
    for (i in data.size / 2 until data.size) {  // 150-299
        data[i] = data[i] * scale
    }
}

scaleGyroData(featureVector, 10.0f)
```

**효과:** 가속도계와 자이로의 크기 균형 맞춤

---

## 📁 새로 추가된 파일 (11개 헬퍼 클래스)

### 데이터 구조
- `Point3f.kt` - 3D 벡터
- `Sample3C.kt` - 리샘플링 결과

### 리샘플링
- `Resample1C.kt` - 1축 리샘플링 (베이스 클래스)
- `Resample3C.kt` - 3축 리샘플링 (선형 보간)

### 미분
- `Slope1C.kt` - 1축 미분
- `Slope3C.kt` - 3축 미분

### 필터
- `Lowpass1C.kt` - 1축 저주파 필터
- `Lowpass3C.kt` - 3축 저주파 필터
- `Highpass1C.kt` - 1축 고주파 필터
- `Highpass3C.kt` - 3축 고주파 필터

### 피크 감지
- `PeakDetector.kt` - 탭 신호 피크 감지

---

## 🔧 주요 변경 사항

### ColumbusGestureSensor.kt

#### 클래스 멤버 변수 추가

```kotlin
// 리샘플러
private val resampleAcc = Resample3C()
private val resampleGyro = Resample3C()

// 필터
private val slopeAcc = Slope3C()
private val slopeGyro = Slope3C()
private val lowpassAcc = Lowpass3C()
private val lowpassGyro = Lowpass3C()
private val highpassAcc = Highpass3C()
private val highpassGyro = Highpass3C()
private val lowpassKey = Lowpass1C()
private val highpassKey = Highpass1C()

// 피크 감지
private val peakDetector = PeakDetector()

// 축별 버퍼 (64 samples/axis)
private val xsAcc = ArrayDeque<Float>()
private val ysAcc = ArrayDeque<Float>()
private val zsAcc = ArrayDeque<Float>()
private val xsGyro = ArrayDeque<Float>()
private val ysGyro = ArrayDeque<Float>()
private val zsGyro = ArrayDeque<Float>()

// Feature Vector (300 floats)
private var featureVector = ArrayList<Float>(300)
private val sizeFeatureWindow = 50
```

#### 초기화 (init 블록)

```kotlin
init {
    // Feature Vector 초기화
    for (i in 0 until 300) {
        featureVector.add(0f)
    }

    // 필터 파라미터 (ML 모드)
    lowpassAcc.setPara(1.0f)        // 최소 필터링
    lowpassGyro.setPara(1.0f)
    highpassAcc.setPara(0.05f)      // 강력한 DC 제거
    highpassGyro.setPara(0.05f)

    // 피크 감지기
    peakDetector.setMinNoiseTolerate(0.02f)
    peakDetector.setWindowSize(8)
}
```

#### 새로운 메서드

1. **updateSensorData()** - 센서 데이터 업데이트 및 동기화
2. **processAccelerometer()** - 가속도계 전처리 파이프라인
3. **processGyroscope()** - 자이로스코프 전처리 파이프라인
4. **recognizeTap()** - 피크 정렬 및 탭 인식
5. **addToFeatureVector()** - Feature Vector 구성
6. **scaleGyroData()** - 자이로 스케일링
7. **reset()** - 파이프라인 리셋

---

## 📊 데이터 흐름 비교

### ❌ 이전 (잘못된 방식)

```
SensorEvent
  → latestAccel/latestGyro (raw)
  → sensorBuffer [ax,ay,az,gx,gy,gz, ax,ay,az,gx,gy,gz, ...] (인터리브)
  → 모델
```

**문제점:**
- ❌ 전처리 없음
- ❌ 피크 정렬 없음
- ❌ 인터리브 구조
- ❌ 자이로 스케일링 없음

### ✅ 수정 후 (TapTap 방식)

```
SensorEvent
  → Resample3C (2.5ms 균일 간격)
  → Slope3C (미분)
  → Lowpass3C (노이즈 제거)
  → Highpass3C (DC offset 제거)
  → ArrayDeque 버퍼 (64 samples × 6 axes)
  → PeakDetector (Z축 피크 감지)
  → 피크 정렬 (peak - 6)
  → Feature Vector [50 ax][50 ay][50 az][50 gx*10][50 gy*10][50 gz*10]
  → 모델 (300 floats)
```

**개선점:**
- ✅ 완전한 전처리 파이프라인
- ✅ 피크 정렬로 일관된 입력
- ✅ 축별 그룹화 구조
- ✅ 자이로 10배 스케일링

---

## 🎯 예상 효과

### 1. **정확도 향상**
- 피크 정렬로 탭 신호가 항상 같은 위치에 정렬
- 전처리로 노이즈 제거 및 신호 품질 향상

### 2. **모델 호환성**
- TapTap 모델이 기대하는 입력 형식 정확히 준수
- 축별 그룹화 + 자이로 스케일링

### 3. **안정성**
- 리샘플링으로 불규칙한 센서 타임스탬프 보정
- 필터링으로 센서 노이즈 감쇄

---

## 🚀 사용 방법

### 1. 파일 복사

모든 파일을 프로젝트의 `com.axion.axgolive.util` 패키지로 복사:

```
com.axion.axgolive.util/
├── ColumbusGestureSensor.kt  (수정됨)
├── TapTapClassifier.kt       (업데이트됨)
├── TapResult.kt
├── DeviceModel.kt
├── Point3f.kt                (신규)
├── Sample3C.kt               (신규)
├── Resample1C.kt             (신규)
├── Resample3C.kt             (신규)
├── Slope1C.kt                (신규)
├── Slope3C.kt                (신규)
├── Lowpass1C.kt              (신규)
├── Lowpass3C.kt              (신규)
├── Highpass1C.kt             (신규)
├── Highpass3C.kt             (신규)
└── PeakDetector.kt           (신규)
```

### 2. 기존 코드와 동일하게 사용

```kotlin
// 초기화
val sensor = ColumbusGestureSensor(
    context = context,
    onGestureDetected = { isDoubleTap ->
        if (isDoubleTap) {
            // 더블 탭 처리
        } else {
            // 트리플 탭 처리
        }
    },
    deviceModel = DeviceModel.AUTO
)

// 시작
sensor.start()

// 민감도 설정 (0.0 ~ 1.0)
sensor.setSensitivity(0.5f)

// 중지
sensor.stop()
```

---

## 🔍 디버깅

### 로그 확인

```kotlin
// TapTap 파이프라인 초기화
D/ColumbusGestureSensor: Initialized with TapTap pipeline

// 센서 모니터링 시작
D/ColumbusGestureSensor: Starting sensor monitoring

// 탭 감지
D/ColumbusGestureSensor: Tap detected! Probability: 0.87, All classes: [0.01, 0.02, ...]
I/ColumbusGestureSensor: Double Tap detected!
```

### 입력 크기 검증

TapTapClassifier에서 자동 검증:

```kotlin
if (sensorData.size != 300) {
    Log.e(TAG, "❌ Invalid input size: ${sensorData.size}, expected: 300")
    Log.e(TAG, "Expected format: [50 ax][50 ay][50 az][50 gx*10][50 gy*10][50 gz*10]")
}
```

---

## ⚠️ 중요 사항

### 1. **모든 헬퍼 클래스 필수**
11개 헬퍼 클래스가 모두 있어야 컴파일 가능

### 2. **패키지명 확인**
모든 파일의 패키지가 `com.axion.axgolive.util`로 일치해야 함

### 3. **TensorFlow Lite 모델**
`assets/columbus/11/` 또는 `assets/columbus/12/`에 모델 파일 필요

### 4. **센서 권한**
AndroidManifest.xml에 센서 권한 불필요 (자동 허용)

---

## 📖 참고 파일

### TapTap 원본 구현

- `/home/user/TapTap/columbus/src/main/java/com/google/android/columbus/sensors/TapRT.kt`
- `/home/user/TapTap/columbus/src/main/java/com/google/android/columbus/sensors/EventIMURT.kt`
- `/home/user/TapTap/columbus/src/main/java/com/google/android/columbus/sensors/GestureSensorImpl.kt`

### 필터 및 리샘플링

- `/home/user/TapTap/columbus/src/main/java/com/google/android/columbus/sensors/Resample3C.kt`
- `/home/user/TapTap/columbus/src/main/java/com/google/android/columbus/sensors/Highpass3C.kt`
- `/home/user/TapTap/columbus/src/main/java/com/google/android/columbus/sensors/Lowpass3C.kt`

---

## 🎉 완료!

이제 센서 데이터가 TapTap 방식으로 정확히 처리되어 모델에 전달됩니다.
