"""Send UTF-8 goals or select a WAV on the phone. No microphone or playback."""
import argparse
import re
import shlex
import subprocess
import sys


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial")
    parser.add_argument("--jar", required=True, help="device path to NanoChute-probe.jar")
    parser.add_argument("--package", required=True, help="single foreground package under test")
    parser.add_argument("--key", default="-", help="private model key path on phone, never the key")
    parser.add_argument("--wav", help="canonical 16 kHz mono PCM16 WAV on the phone, max 30 s")
    parser.add_argument("--audio-key", default="-", help="audio model key path on phone")
    parser.add_argument("--scope", help="optional inclusive rectangle x1,y1,x2,y2 on a 0..999 grid")
    parser.add_argument("--execute", action="store_true", help="execute low-risk actions instead of preview")
    args = parser.parse_args()
    if not re.fullmatch(r"/data/local/tmp/[\w./-]+\.jar", args.jar) or ".." in args.jar:
        parser.error("Use a probe JAR under /data/local/tmp")
    if any(p != "-" and not p.startswith("/") for p in (args.key, args.audio_key)):
        parser.error("Pass a path on the phone, never a credential")
    if args.wav is None and args.audio_key != "-":
        parser.error("--audio-key requires --wav")
    if args.wav is not None and not args.wav.startswith("/"):
        parser.error("Use an absolute WAV path on the phone")
    adb = ["adb"] + (["-s", args.serial] if args.serial else [])
    shell = ["app_process", "/system/bin", "io.mobidive.app.ContinuousProbe",
             "execute" if args.execute else "preview", args.package, args.wav or "--text",
             args.audio_key, args.key]
    if args.scope:
        shell.append(args.scope)
    command = "CLASSPATH=" + shlex.quote(args.jar) + " " + shlex.join(shell)
    if args.wav:
        return subprocess.call(adb + ["shell", "-T", command], stdin=subprocess.DEVNULL)
    print("执行模式" if args.execute else "只预览", "· 每行提交一个完整目标，空行结束输入并等待最后一项。", flush=True)
    with subprocess.Popen(adb + ["shell", "-T", command], stdin=subprocess.PIPE) as phone:
        try:
            for line in sys.stdin:
                goal = line.strip()
                if not goal:
                    break
                if len(goal.encode("utf-16-le")) > 4096:
                    print("目标过长，未提交。", flush=True)
                    continue
                # No part of the goal is parsed by the host shell or the device shell.
                phone.stdin.write(goal.encode("utf-8") + b"\n")
                phone.stdin.flush()
        except BrokenPipeError:
            pass
        finally:
            phone.stdin.close()
        return phone.wait()


if __name__ == "__main__":
    sys.exit(main())
