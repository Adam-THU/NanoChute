"""Dependency-free JVM test runner and Android SDK build. No device or network access."""
import argparse
import datetime
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parent
MAIN = ROOT / "app/src/main"
PKG = Path("io/mobidive/app")
SRC = MAIN / "java" / PKG
SDK_VERSION = "android-34"
TOOLS_VERSION = "35.0.0"
DEFAULT_OUT = Path("D:/CodexArtifacts/NanoChute") if os.name == "nt" else Path.home() / "NanoChuteBuilds"
DEBUG_APK = "NanoChute-debug.apk"


def debug_key(base):
    """Keep the original debug certificate for upgrades on existing development machines."""
    key = base / "nanochute-debug.jks"
    if key.exists():
        return key
    previous = base / "mobidive-debug.jks"
    if not previous.exists() and base == DEFAULT_OUT.resolve():
        old_dir = "MobiDive" if os.name == "nt" else "MobiDiveBuilds"
        previous = base.parent / old_dir / "mobidive-debug.jks"
    return previous if previous.is_file() else key


def tool(folder, name):
    return str(folder / (name + (".exe" if os.name == "nt" else "")))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=["test", "apk", "all"], default="all", nargs="?")
    parser.add_argument("--sdk", default=os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT"))
    parser.add_argument("--jdk", default=os.environ.get("JAVA_HOME"))
    parser.add_argument("--out", type=Path, default=DEFAULT_OUT)
    parser.add_argument("--probe", action="store_true",
                        help="also build a standalone adb test JAR, never packaged in the APK")
    parser.add_argument("--lab", action="store_true",
                        help="enable run-as local model credentials on a dedicated debug phone")
    args = parser.parse_args()
    if args.mode != "test" and not args.sdk:
        parser.error("Set ANDROID_HOME or --sdk")
    if not args.jdk and not shutil.which("javac"):
        parser.error("Set JAVA_HOME or --jdk to a JDK 17 installation")
    jdk = Path(args.jdk).resolve() / "bin" if args.jdk else Path(shutil.which("javac")).resolve().parent
    base = args.out.resolve()
    if base == ROOT or ROOT in base.parents:
        parser.error("--out must be outside the source tree")
    base.mkdir(exist_ok=True, parents=True)
    build = Path(tempfile.mkdtemp(prefix=datetime.datetime.now().strftime("%Y%m%d-%H%M%S-"), dir=base))
    print("Output:", build, flush=True)
    env = dict(os.environ, TEMP=str(build), TMP=str(build), TMPDIR=str(build))
    java = [tool(jdk, "java"), "-Djava.io.tmpdir=" + str(build)]
    javac = [tool(jdk, "javac"), "-J-Djava.io.tmpdir=" + str(build), "--release", "8", "-encoding", "UTF-8"]

    def run(*cmd):
        subprocess.run(list(map(str, cmd)), cwd=build, env=env, check=True)

    if args.mode != "apk":
        tests = sorted((ROOT / "tests" / PKG).glob("*Test.java"))
        if not tests:
            raise SystemExit("No tests found")
        pure = sorted(file for file in SRC.glob("*.java")
                      if file.stem not in {"ScreenService", "MainActivity", "ChatBackend",
                                           "DiveService", "AndroidFrames", "LabEndpoints"})
        run(*javac, "-d", "tests", *pure, *tests)
        for case in tests:
            run(*java, "-ea", "-cp", "tests", "io.mobidive.app." + case.stem)
        print("All JVM suites passed", flush=True)
    if args.mode == "test":
        return

    sdk = Path(args.sdk).resolve()
    platform = sdk / "platforms" / SDK_VERSION / "android.jar"
    tools = sdk / "build-tools" / TOOLS_VERSION
    aapt = tool(tools, "aapt2")
    run(aapt, "compile", "--dir", MAIN / "res", "-o", "res.zip")
    manifest = MAIN / "AndroidManifest.xml"
    if args.lab:
        source = manifest.read_text(encoding="utf-8")
        manifest = build / "AndroidManifest.xml"
        manifest.write_text(source.replace("<application ", '<application android:debuggable="true" ', 1),
                            encoding="utf-8")
    run(aapt, "link", "-o", "base.apk", "-I", platform, "--manifest",
        manifest, "--java", "gen", "res.zip")
    run(*javac, "-cp", platform, "-d", "classes", *sorted(SRC.glob("*.java")),
        *sorted((build / "gen").rglob("*.java")))
    run(*java, "-cp", tools / "lib/d8.jar", "com.android.tools.r8.D8",
        "--min-api", 33, "--lib", platform, "--output", build,
        *sorted((build / "classes").rglob("*.class")))
    with zipfile.ZipFile(build / "base.apk", "a", zipfile.ZIP_DEFLATED) as apk:
        apk.write(build / "classes.dex", "classes.dex")
    run(tool(tools, "zipalign"), "-f", "4", "base.apk", "aligned.apk")
    key = debug_key(base)
    if not key.exists():
        run(tool(jdk, "keytool"), "-genkeypair", "-keystore", key, "-storepass", "android",
            "-keypass", "android", "-alias", "debug", "-dname", "CN=NanoChute Local Debug",
            "-keyalg", "RSA", "-keysize", "2048", "-validity", "3650", "-noprompt")
    sign = java + ["-jar", tools / "lib/apksigner.jar"]
    run(*sign, "sign", "--ks", key, "--ks-pass", "pass:android",
        "--out", DEBUG_APK, "aligned.apk")
    run(*sign, "verify", "--verbose", DEBUG_APK)
    print("Verified:", build / DEBUG_APK)
    if args.probe:
        run(*javac, "-cp", os.pathsep.join([str(platform), str(build / "classes")]),
            "-d", "probe", *sorted((ROOT / "probe" / PKG).glob("*.java")))
        jar = build / "NanoChute-probe.jar"
        run(*java, "-cp", tools / "lib/d8.jar", "com.android.tools.r8.D8",
            "--min-api", 33, "--lib", platform, "--output", jar,
            *sorted((build / "classes").rglob("*.class")),
            *sorted((build / "probe").rglob("*.class")))
        print("Probe:", jar)


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as error:
        sys.exit(error.returncode)
