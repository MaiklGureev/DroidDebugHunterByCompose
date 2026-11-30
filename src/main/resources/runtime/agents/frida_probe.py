"""Read-only Frida handshake over an ADB forward owned by the desktop app."""

import json
import sys
import threading

import frida


def probe():
    device = frida.get_device_manager().add_remote_device(sys.argv[1])
    parameters = device.query_system_parameters()
    arch = parameters.get("arch", "")
    result = {
        "arch": {"ia32": "x86", "x64": "x86_64", "aarch64": "arm64"}.get(arch, arch),
    }
    if len(sys.argv) > 2:
        package = sys.argv[2]
        result["appRunning"] = any(
            app.identifier == package and app.pid > 0
            for app in device.enumerate_applications()
        )
    return result


def main(timeout=5):
    # Bound the native Frida handshake itself, including an ADB forward whose server
    # accepts a connection but never responds. The JVM timeout remains a final guard.
    cancellable = frida.Cancellable()
    timer = threading.Timer(timeout, cancellable.cancel)
    timer.daemon = True
    timer.start()
    try:
        with cancellable:
            return probe()
    finally:
        timer.cancel()


if __name__ == "__main__":
    try:
        result = main()
    except Exception as error:
        result = {"error": type(error).__name__, "detail": str(error)}
        if result["error"] == "OperationCancelledError":
            result = {"error": "ProbeTimeout", "detail": "Frida handshake timed out after 5 seconds"}
    print(json.dumps(result), flush=True)
    frida.shutdown()
