package com.audioshare.app.core

object NativeCore {
    val isLoaded: Boolean

    init {
        isLoaded = try {
            System.loadLibrary("audioshare_android_ffi")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    external fun coreVersion(): String
    external fun createSession(): Long
    external fun destroySession(handle: Long)
    external fun getClientX25519Pub(handle: Long): String
    external fun configureSession(
        handle: Long,
        specJson: String,
        peerX25519PubB64: String,
        wrappedRoomKeyB64: String,
        keyId: Int,
        orderedStream: Boolean,
    ): String

    external fun changeRoute(handle: Long, targetMs: Int, ordered: Boolean)
    external fun encryptMicPacket(handle: Long, packet: ByteArray): ByteArray?
    external fun pushPacket(handle: Long, packet: ByteArray, length: Int): Boolean
    external fun pullPcmFrame(handle: Long): ByteArray?
    external fun getMetricsJson(handle: Long): String

    fun safeCoreVersion(): String {
        return if (isLoaded) coreVersion() else "Native library not loaded"
    }
}
