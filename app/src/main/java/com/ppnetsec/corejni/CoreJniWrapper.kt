package com.ppnetsec.corejni

/**
 * The binding to Keyhan's own library (libcore-api.so, by Payam Pardaz), which is not part of this
 * repository. The library looks this class, its methods and the classes in CoreJniTypes.kt up by
 * name and signature, so none of them can be renamed or moved.
 *
 * It keeps its state in globals: use one instance at a time (see app.tunely.keyhan.KeyhanLink).
 */
class CoreJniWrapper(private val listener: Listener) {

    /** Called on the library's own threads. */
    interface Listener {
        fun onSignedIn(server: String, userId: Long)
        fun onSignInFailed(server: String, code: Long)
        fun onStopped()
        /** [retry] is false when the server doesn't want the client back. */
        fun onDisconnected(server: String, retry: Boolean)
        /** Answer with [setDialogGetStringResult]. */
        fun onTextWanted(title: String, hint: String, timeoutSeconds: Int)
        /** Answer with [setAuthenticationMethod]. [methods] is a set of the AUTH_ bits. */
        fun onMethodWanted(methods: Int)
        /** Answer with [setOtpValue]. */
        fun onCodeWanted(phoneNumber: String, type: String, secondsForNewCode: Int)
        fun onPushSent()
        /** The user has to register [code] in an authenticator app. */
        fun onRegistrationCode(code: String)
        fun onLog(level: Int, message: String)
    }

    fun initialize(major: Int, minor: Int, patch: Int, build: Int, logFile: String, logSize: Int): Boolean {
        jniSetVersionInfo(major, minor, patch, build)
        return jniInitialize(logFile, logSize)
    }

    fun finish() = jniFinalize()

    private external fun jniInitialize(logFile: String, logSize: Int): Boolean
    private external fun jniFinalize()
    private external fun jniSetVersionInfo(major: Int, minor: Int, patch: Int, build: Int)

    external fun moduleInitialize(type: Int, params: ByteArray): Int
    external fun moduleLogin(pin: ByteArray): Int
    external fun moduleLogout()
    external fun moduleChangePin(oldPin: ByteArray, newPin: ByteArray): ByteArray?

    external fun kipsInit(localIp: String, port: Int): Int
    external fun kipsStart(tunFd: Int): Int
    external fun kipsFinish()
    external fun kipsChangeServer(ip: String): Int
    external fun kipsGetSocket(): Int
    external fun kipsGetLocalIp(): Long
    external fun kipsAddSimplePolicies(userId: Long, policies: ByteArray?, patAddresses: LongArray?): Int

    external fun authenticationInit(type: Int, localIp: String, machineId: Long): Int
    external fun authenticationStart(serverIp: String, serverId: Long, userId: Long): Int
    external fun authenticationStop()
    external fun authenticationCleanup()
    external fun setAuthenticationMethod(method: Int)
    external fun setDialogGetStringResult(text: String?)
    external fun setOtpValue(code: String)

    external fun getClientPolicies(): ClientPolicies?
    external fun getKipsPolicies(): KipsPolicies?
    external fun getServerNeighborPolicies(): ServerNeighborPolicies?
    external fun getUpdateInfo(): ClientUpdateInfo?

    // Called by the library.

    private fun nativeAuthenticationSucceededCallback(server: String?, userId: Long) = listener.onSignedIn(server.orEmpty(), userId)
    private fun nativeAuthenticationFailedCallback(server: String?, code: Long) = listener.onSignInFailed(server.orEmpty(), code)
    private fun nativeAuthenticationStoppedCallback() = listener.onStopped()
    private fun nativeServerDisconnectCallback(server: String?, retry: Boolean) = listener.onDisconnected(server.orEmpty(), retry)
    private fun nativeDialogGetStringCallback(title: String?, hint: String?, timeout: Int) = listener.onTextWanted(title.orEmpty(), hint.orEmpty(), timeout)
    private fun nativeSelectMfaCallback(methods: Int) = listener.onMethodWanted(methods)
    private fun nativeSendOtpCallback(phoneNumber: String?, type: String?, secondsForNewOtp: Int) =
        listener.onCodeWanted(phoneNumber.orEmpty(), type.orEmpty(), secondsForNewOtp)
    private fun nativeSendPushCallback() = listener.onPushSent()
    private fun nativeSendQrCode(registrationCode: String?) = listener.onRegistrationCode(registrationCode.orEmpty())
    private fun nativeLogMessageCallback(level: Int, message: String?) = listener.onLog(level, message.orEmpty())

    companion object {
        const val MODULE_USF4 = 4
        const val MODULE_USF5 = 5

        const val AUTH_PRE_SHARED_KEY = 1
        const val AUTH_PASSWORD = 2
        const val AUTH_CODE = 4
        const val AUTH_PUSH = 8
        const val AUTH_CERTIFICATE = 16
    }
}
