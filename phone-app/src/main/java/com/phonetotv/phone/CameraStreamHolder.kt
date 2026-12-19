package com.phonetotv.phone

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

object CameraStreamHolder {
    private val lock = ReentrantLock()
    private val frameReady = lock.newCondition()

    @Volatile
    var isCameraStreaming: Boolean = false

    @Volatile
    var isFrontCamera: Boolean = false

    @Volatile
    var latestJpeg: ByteArray? = null

    @Volatile
    var frameSeq: Long = 0L

    fun updateFrame(jpeg: ByteArray) {
        lock.withLock {
            latestJpeg = jpeg
            frameSeq++
            frameReady.signalAll()
        }
    }

    fun awaitNextFrame(lastSeq: Long, timeoutMs: Long = 1000L): Pair<Long, ByteArray>? {
        lock.withLock {
            if (frameSeq == lastSeq && isCameraStreaming) {
                try {
                    frameReady.await(timeoutMs, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    return null
                }
            }
            val data = latestJpeg ?: return null
            return Pair(frameSeq, data)
        }
    }

    fun clear() {
        lock.withLock {
            isCameraStreaming = false
            latestJpeg = null
            frameSeq++
            frameReady.signalAll()
        }
    }
}
