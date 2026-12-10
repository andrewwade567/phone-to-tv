package com.phonetotv.phone

object ScreenCastHolder {
    val frameLock = java.lang.Object()

    @Volatile
    var isCasting: Boolean = false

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
        synchronized(frameLock) {
            frameLock.notifyAll()
        }
    }

    fun clear() {
        isCasting = false
        latestJpeg = null
        frameWidth = 0
        frameHeight = 0
        frameSeq += 1
        synchronized(frameLock) {
            frameLock.notifyAll()
        }
    }
}
