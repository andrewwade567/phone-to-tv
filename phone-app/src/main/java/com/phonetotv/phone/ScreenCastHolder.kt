package com.phonetotv.phone

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

object ScreenCastHolder {
    private val lock = ReentrantLock()
    private val frameReady = lock.newCondition()
    private val audioSubscribers = CopyOnWriteArrayList<LinkedBlockingQueue<ByteArray>>()

    @Volatile
    var isCasting: Boolean = false

    @Volatile
    var isAudioActive: Boolean = false

    @Volatile
    var latestJpeg: ByteArray? = null

    @Volatile
    var frameSeq: Long = 0L

    @Volatile
    var frameWidth: Int = 0

    @Volatile
    var frameHeight: Int = 0

    fun updateFrame(jpeg: ByteArray, width: Int, height: Int) {
        latestJpeg = jpeg
        frameWidth = width
        frameHeight = height
        frameSeq += 1
        lock.withLock {
            frameReady.signalAll()
        }
    }

    fun awaitNextFrame(lastSeq: Long, timeoutMs: Long) {
        lock.withLock {
            if (frameSeq == lastSeq && isCasting) {
                try {
                    frameReady.await(timeoutMs, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                }
            }
        }
    }

    fun subscribeAudio(): LinkedBlockingQueue<ByteArray> {
        val q = LinkedBlockingQueue<ByteArray>(24)
        audioSubscribers.add(q)
        return q
    }

    fun unsubscribeAudio(q: LinkedBlockingQueue<ByteArray>) {
        audioSubscribers.remove(q)
    }

    fun pushAudio(pcmChunk: ByteArray) {
        for (q in audioSubscribers) {
            if (!q.offer(pcmChunk)) {
                q.poll()
                q.offer(pcmChunk)
            }
        }
    }

    fun clear() {
        isCasting = false
        isAudioActive = false
        latestJpeg = null
        frameWidth = 0
        frameHeight = 0
        frameSeq += 1
        audioSubscribers.clear()
        lock.withLock {
            frameReady.signalAll()
        }
    }
}
