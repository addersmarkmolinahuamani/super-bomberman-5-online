package com.sb5online.app

import android.content.Context
import android.view.Surface
import java.io.File
import java.util.zip.CRC32

object SnesButtons {
    const val B      = 1 shl 0
    const val Y      = 1 shl 1
    const val SELECT = 1 shl 2
    const val START  = 1 shl 3
    const val UP     = 1 shl 4
    const val DOWN   = 1 shl 5
    const val LEFT   = 1 shl 6
    const val RIGHT  = 1 shl 7
    const val A      = 1 shl 8
    const val X      = 1 shl 9
    const val L      = 1 shl 10
    const val R      = 1 shl 11
}

class SnesEngine {
    companion object {
        init {
            System.loadLibrary("snes_engine")
        }

        fun crc32Hex(bytes: ByteArray): String {
            val crc = CRC32()
            crc.update(bytes)
            return "%08X".format(crc.value)
        }
    }

    fun initAndLoad(context: Context, romFile: File, romBytes: ByteArray): Boolean {
        val corePath = File(context.applicationInfo.nativeLibraryDir, "libsnes9x_core.so").absolutePath
        val saveDir = File(context.filesDir, "saves").apply { mkdirs() }.absolutePath
        return nativeInitAndLoad(corePath, romFile.absolutePath, romBytes, saveDir)
    }

    fun setSurface(surface: Surface?) = nativeSetSurface(surface)

    fun stepFrame(
        p0: Int,
        p1: Int,
        p2: Int,
        p3: Int,
        p4: Int,
        renderOutput: Boolean
    ) = nativeStepFrame(p0, p1, p2, p3, p4, renderOutput)

    fun serializeState(): ByteArray? = nativeSerializeState()

    fun unserializeState(state: ByteArray): Boolean = nativeUnserializeState(state)

    fun reset() = nativeReset()

    fun setMuted(muted: Boolean) = nativeSetMuted(muted)

    fun getFps(): Double = nativeGetFps()

    fun shutdown() = nativeShutdown()

    private external fun nativeInitAndLoad(
        corePath: String,
        romPath: String,
        romBytes: ByteArray,
        saveDir: String
    ): Boolean

    private external fun nativeSetSurface(surface: Surface?)

    private external fun nativeStepFrame(
        p0: Int,
        p1: Int,
        p2: Int,
        p3: Int,
        p4: Int,
        renderOutput: Boolean
    )

    private external fun nativeSerializeState(): ByteArray?

    private external fun nativeUnserializeState(state: ByteArray): Boolean

    private external fun nativeReset()

    private external fun nativeSetMuted(muted: Boolean)

    private external fun nativeGetFps(): Double

    private external fun nativeShutdown()
}
