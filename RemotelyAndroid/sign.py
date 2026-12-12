import os
import secrets
import subprocess
import sys
import tempfile
from pathlib import Path
from types import SimpleNamespace

sys.path.insert(0, str(Path(os.environ["REBUILT_WORKSPACE"]) / "ReScreen/android"))
import build
from host import tool
from resolve import jdk


def main():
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
    build.run(main)
