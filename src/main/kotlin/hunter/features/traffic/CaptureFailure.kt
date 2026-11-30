package hunter.features.traffic

import hunter.core.tr

internal fun captureFailure(message: String): String =
    if (message.contains("android.os.Process.setArgV0()", ignoreCase = true))
        tr("Frida cannot launch apps on this Android build. With a root server: Open the app manually, disable Launch app at startup and retry. Capture will start after attachment; early startup requests will be missed. Rootless Gadget requires app launch and cannot use this workaround. Alternatively, use HTTP(S) proxy.") + "\nFrida: " + message
    else message
