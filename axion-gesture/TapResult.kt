package com.axion.axgolive.util

/**
 * 분류 결과
 */
data class TapResult(
    val probabilities: FloatArray,
    val tapProbability: Float,
    val isTap: Boolean
) {
    companion object {
        val EMPTY = TapResult(
            probabilities = FloatArray(7),
            tapProbability = 0f,
            isTap = false
        )
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as TapResult
        if (!probabilities.contentEquals(other.probabilities)) return false
        if (tapProbability != other.tapProbability) return false
        if (isTap != other.isTap) return false
        return true
    }

    override fun hashCode(): Int {
        var result = probabilities.contentHashCode()
        result = 31 * result + tapProbability.hashCode()
        result = 31 * result + isTap.hashCode()
        return result
    }
}
