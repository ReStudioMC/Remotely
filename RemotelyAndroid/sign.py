import os
import secrets
import subprocess
import sys
import tempfile
from pathlib import Path
from types import SimpleNamespace


def release(source, output):
    required = ("KEYSTORE", "KEY_ALIAS", "STORE_PASSWORD", "KEY_PASSWORD")
    if any(not os.getenv("RESTUDIO_ANDROID_" + name) for name in required):
        raise SystemExit("Direct signing requires RESTUDIO_ANDROID_KEYSTORE, KEY_ALIAS, STORE_PASSWORD and KEY_PASSWORD")
    sdk = os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT")
    tools = (Path(sdk) if sdk else Path.home() / ".local/share/android-sdk") / "build-tools/36.0.0"
    java = "java.exe" if os.name == "nt" else "java"
    if os.getenv("JAVA_HOME"):
        java = Path(os.environ["JAVA_HOME"]) / "bin" / java
    signer = [java, "-jar", tools / "lib/apksigner.jar"]
    if source.resolve() == output.resolve():
        raise SystemExit("Specify a separate signed APK output")
    aapt = tools / ("aapt2.exe" if os.name == "nt" else "aapt2")
    badging = subprocess.check_output([aapt, "dump", "badging", source])
    if not badging.startswith(b"package: name='redxax.oxy.remotely.android' ") or b"uses-permission: name='android.permission.REQUEST_INSTALL_PACKAGES'" not in badging:
        raise SystemExit("Direct signing requires the Remotely direct APK")
    with tempfile.TemporaryDirectory(prefix="android-release-", dir=output.parent) as directory:
        signed = Path(directory) / "release.apk"
        subprocess.run([*signer, "sign", "--ks", os.environ["RESTUDIO_ANDROID_KEYSTORE"],
                        "--ks-key-alias", os.environ["RESTUDIO_ANDROID_KEY_ALIAS"],
                        "--ks-pass", "env:RESTUDIO_ANDROID_STORE_PASSWORD", "--key-pass", "env:RESTUDIO_ANDROID_KEY_PASSWORD",
                        "--v4-signing-enabled", "false", "--out", signed, source], check=True)
        subprocess.run([*signer, "verify", "--verbose", "--print-certs", signed], check=True)
        signed.replace(output)


def debug():
    from host import tool
    from resolve import jdk

    home = jdk(SimpleNamespace(jdks={}, inputs=set()), 21)
    signer = [tool(home, "java"), "-jar", build.sdk_home() / "build-tools/36.0.0/lib/apksigner.jar"]
    source = Path(os.environ["REBUILT_NEED_ANDROID"]) / "Remotely-android-unsigned.apk"
    output = build.OUT / "Remotely-android-debug.apk"
    with tempfile.TemporaryDirectory(prefix="android-sign-") as directory:
        key = Path(directory) / "test.p12"
        env = dict(os.environ, SIGN_PASSWORD=secrets.token_urlsafe(32))
        subprocess.run([tool(home, "keytool"), "-genkeypair", "-noprompt", "-alias", "testing", "-keyalg", "RSA",
                        "-keysize", "2048", "-validity", "30", "-dname", "CN=Disposable Android Test", "-storetype", "PKCS12",
                        "-keystore", key, "-storepass:env", "SIGN_PASSWORD"], env=env, check=True)
        subprocess.run([*signer, "sign", "--ks", key, "--ks-key-alias", "testing", "--ks-pass", "env:SIGN_PASSWORD",
                        "--v4-signing-enabled", "false", "--out", output, source], env=env, check=True)
    subprocess.run([*signer, "verify", "--verbose", output], check=True)


if __name__ == "__main__":
    if sys.argv[1:2] == ["--release"]:
        if len(sys.argv) != 4:
            raise SystemExit("Usage: sign.py --release INPUT.apk OUTPUT.apk")
        try:
            release(Path(sys.argv[2]), Path(sys.argv[3]))
        except (OSError, subprocess.CalledProcessError):
            raise SystemExit("Direct APK signing or verification failed") from None
    elif len(sys.argv) == 1:
        sys.path.insert(0, str(Path(os.environ["REBUILT_WORKSPACE"]) / "ReScreen/android"))
        import build
        build.run(debug)
    else:
        raise SystemExit("Unknown signing mode")
