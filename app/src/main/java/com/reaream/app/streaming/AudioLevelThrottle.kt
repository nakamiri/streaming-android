package com.reaream.app.streaming

/**
 * Passes audio levels on at most once per [intervalNs], as the peak seen since the last time.
 * Not thread-safe: one audio thread feeds it.
 */
internal class AudioLevelThrottle(
    private val intervalNs: Long,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private var peakInput = 0f
    private var peakOutput = 0f
    private var publishedAtNs = 0L
    private var published = false

    fun reset() {
        peakInput = 0f
        peakOutput = 0f
        published = false
    }

    /** Calls [publish] with the peaks when the interval has passed; the first levels go out at once. */
    fun offer(inputLevel: Float, outputLevel: Float, publish: (input: Float, output: Float) -> Unit) {
        peakInput = maxOf(peakInput, inputLevel)
        peakOutput = maxOf(peakOutput, outputLevel)
        val now = nanoTime()
        if (published && now - publishedAtNs < intervalNs) return
        published = true
        publishedAtNs = now
        val input = peakInput
        val output = peakOutput
        peakInput = 0f
        peakOutput = 0f
        publish(input, output)
    }
}
