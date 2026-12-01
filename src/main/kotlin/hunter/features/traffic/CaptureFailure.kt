package hunter.features.traffic

import hunter.core.tr

internal fun captureFailure(message: String): String = when {
    message.contains("android.os.Process.setArgV0()", ignoreCase = true) ->
        tr("Frida cannot launch apps on this Android build. With a root server: Open the app manually, disable Launch app at startup and retry. Capture will start after attachment; early startup requests will be missed. Rootless Gadget requires app launch and cannot use this workaround. Alternatively, use HTTP(S) proxy.") + "\nFrida: " + message
    message.contains("unexpected handshake reply", ignoreCase = true) ||
        message.contains("connection closed", ignoreCase = true) ->
        tr("Frida lost the connection. Check ADB and confirm that the Frida client, server or Gadget use the same version. Then retry.") + "\nFrida: " + message
    else -> message
}

internal fun captureDetachMessage(reason: String): String = when (reason) {
    "process-terminated", "process-replaced" ->
        tr("Android ended or restarted the target process. Check the crash buffer in Logcat and retry.")
    "connection-terminated", "device-lost", "server-terminated" ->
        tr("Frida lost the connection. Check ADB and confirm that the Frida client, server or Gadget use the same version. Then retry.")
    else ->
        tr("The capture engine exited. See the journal for details.")
}
