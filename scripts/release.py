"""One-command release script for 电能表速查 (lives inside repo; zero secrets hardcoded).

Usage:
  python scripts/release.py --version 3.1.0 --code 23 [--build-only] [--publish-pgyer]

Environment variables (for CI / local release, never stored in git or APK):
  TONGSHI_KEY_PASSWORD  Keystore password (or read from signing/release.properties outside git)
  PGYER_API_KEY         Optional Pgyer _api_key for --publish-pgyer API upload
  TONGSHI_TOOLS_DIR     Path to JDK/buildtools/platform/zxing-core directory
"""
from pathlib import Path
import argparse, hashlib, json, os, re, shutil, subprocess, sys, urllib.request, xml.etree.ElementTree as ET, zipfile

sys.stdout.reconfigure(encoding="utf-8", errors="replace")
ROOT = Path(__file__).resolve().parent.parent
DEFAULT_TOOLS = Path(r"C:\Users\Administrator.DESKTOP-4R3JBU3\Documents\Codex\2026-10-06\new-chat\work\tools")
DEFAULT_SIGNING = Path(r"C:\Users\Administrator.DESKTOP-4R3JBU3\Documents\Codex\2026-10-06\new-chat\outputs\TongshiLookup\signing")


def sync_version(version: str, code: int):
    # 1. app/build.gradle
    gradle = ROOT / "app/build.gradle"
    txt = gradle.read_text(encoding="utf-8")
    txt = re.sub(r"versionCode\s+\d+", f"versionCode {code}", txt)
    txt = re.sub(r"versionName\s+'[^']+'", f"versionName '{version}'", txt)
    gradle.write_text(txt, encoding="utf-8")

    # 2. AndroidManifest.xml
    manifest = ROOT / "app/src/main/AndroidManifest.xml"
    mtxt = manifest.read_text(encoding="utf-8")
    mtxt = re.sub(r'android:versionCode="\d+"', f'android:versionCode="{code}"', mtxt)
    mtxt = re.sub(r'android:versionName="[^"]+"', f'android:versionName="{version}"', mtxt)
    manifest.write_text(mtxt, encoding="utf-8")

    # 3. index.html
    html = ROOT / "app/src/main/assets/index.html"
    htxt = html.read_text(encoding="utf-8")
    htxt = re.sub(r"电能表速查 · [0-9]+\.[0-9]+\.[0-9]+", f"电能表速查 · {version}", htxt)
    html.write_text(htxt, encoding="utf-8")

    # 4. update.json
    upd = ROOT / "update.json"
    data = json.loads(upd.read_text(encoding="utf-8"))
    data["versionCode"] = code
    data["versionName"] = version
    data["apkUrl"] = f"https://github.com/qqpeoij/StateGrid-Meter-Lookup/releases/download/v{version}/TongshiLookup-v{version}.apk"
    upd.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"VERSION_SYNCED {version} (code={code})")


def update_manifest_digest(apk_path: Path):
    sha = hashlib.sha256(apk_path.read_bytes()).hexdigest()
    size = apk_path.stat().st_size
    upd = ROOT / "update.json"
    data = json.loads(upd.read_text(encoding="utf-8"))
    data["sha256"] = sha
    data["apkSize"] = size
    upd.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"UPDATE_JSON_DIGEST sha256={sha} size={size}")


def build_apk(version: str, code: int, out_dir: Path, tools_dir: Path, signing_dir: Path) -> Path:
    jdk = next((tools_dir / "jdk").glob("jdk-*"))
    bt = tools_dir / "buildtools/android-14"
    android_jar = tools_dir / "platform/android-34/android.jar"
    core_jar = tools_dir / "zxing-core-3.5.3.jar"
    main_dir = ROOT / "app/src/main"
    build = ROOT / "build-cli"
    if build.exists():
        shutil.rmtree(build)
    build.mkdir(parents=True)

    env = os.environ.copy()
    env["JAVA_HOME"] = str(jdk)
    env["PATH"] = str(jdk / "bin") + os.pathsep + env.get("PATH", "")

    def run(cmd):
        p = subprocess.run([str(x) for x in cmd], env=env, cwd=ROOT, text=True,
                           encoding="utf-8", errors="replace", stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        if p.stdout.strip():
            print(p.stdout.strip(), flush=True)
        if p.returncode:
            raise RuntimeError("Command failed: " + " ".join(str(a) for a in cmd))

    merged_assets = build / "merged-assets"
    shutil.copytree(main_dir / "assets", merged_assets)
    pgyer_props = signing_dir / "pgyer.properties"
    if pgyer_props.is_file():
        shutil.copyfile(pgyer_props, merged_assets / "pgyer-local.properties")
        print("PGYER_LOCAL_CONFIG_INJECTED (outside git)")

    run([bt / "aapt2.exe", "compile", "--dir", main_dir / "res", "-o", build / "res.zip"])
    run([bt / "aapt2.exe", "link", "-o", build / "resources.apk", "-I", android_jar,
         "--manifest", main_dir / "AndroidManifest.xml",
         "--min-sdk-version", "26", "--target-sdk-version", "34",
         "--version-code", str(code), "--version-name", version,
         "-A", merged_assets, build / "res.zip"])

    cls_dir = build / "classes"
    cls_dir.mkdir()
    sources = list((main_dir / "java").rglob("*.java"))
    run([jdk / "bin/javac.exe", "-encoding", "UTF-8", "-source", "8", "-target", "8",
         "-classpath", os.pathsep.join([str(android_jar), str(core_jar)]), "-d", cls_dir, *sources])

    with zipfile.ZipFile(build / "classes.jar", "w", zipfile.ZIP_DEFLATED) as z:
        for f in cls_dir.rglob("*.class"):
            z.write(f, f.relative_to(cls_dir).as_posix())

    dex_dir = build / "dex"
    dex_dir.mkdir()
    run([jdk / "bin/java.exe", "-cp", bt / "lib/d8.jar", "com.android.tools.r8.D8",
         "--release", "--min-api", "26", "--lib", android_jar, "--output", dex_dir,
         build / "classes.jar", core_jar])

    shutil.copyfile(build / "resources.apk", build / "unsigned.apk")
    with zipfile.ZipFile(build / "unsigned.apk", "a", zipfile.ZIP_DEFLATED) as z:
        for f in dex_dir.glob("*.dex"):
            z.write(f, f.name)

    run([bt / "zipalign.exe", "-f", "4", build / "unsigned.apk", build / "aligned.apk"])

    password = os.environ.get("TONGSHI_KEY_PASSWORD", "")
    secret_file = signing_dir / "release.properties"
    if not password and secret_file.exists():
        props = dict(line.split("=", 1) for line in secret_file.read_text(encoding="utf-8").splitlines() if "=" in line)
        password = props.get("storePassword", "")
    if not password:
        raise RuntimeError("Missing TONGSHI_KEY_PASSWORD or signing/release.properties")
    env["TONGSHI_KEY_PASSWORD"] = password

    out_dir.mkdir(parents=True, exist_ok=True)
    apk = out_dir / f"电能表速查-{version}.apk"
    run([jdk / "bin/java.exe", "-jar", bt / "lib/apksigner.jar", "sign",
         "--ks", signing_dir / "tongshi-release.jks", "--ks-key-alias", "tongshi",
         "--ks-pass", "env:TONGSHI_KEY_PASSWORD", "--key-pass", "env:TONGSHI_KEY_PASSWORD",
         "--v4-signing-enabled", "false", "--out", apk, build / "aligned.apk"])
    run([jdk / "bin/java.exe", "-jar", bt / "lib/apksigner.jar", "verify", "--verbose", apk])
    shutil.rmtree(build, ignore_errors=True)
    return apk


def load_pgyer_api_key(signing_dir: Path) -> str:
    """Loads PGYER_API_KEY from env or outside-git signing/pgyer.properties without printing it."""
    api_key = os.environ.get("PGYER_API_KEY", "").strip()
    if api_key:
        return api_key
    props_file = signing_dir / "pgyer.properties"
    if props_file.exists():
        for line in props_file.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            if k.strip() == "PGYER_API_KEY" and v.strip():
                return v.strip()
    raise RuntimeError("Missing PGYER_API_KEY env var or signing/pgyer.properties")


def request_pgyer_cos_token(api_key: str, description: str) -> dict:
    """Requests a one-time COS upload token from Pgyer official API v2."""
    import json
    import urllib.parse
    import urllib.request

    payload = urllib.parse.urlencode({
        "_api_key": api_key,
        "buildType": "android",
        "buildUpdateDescription": description,
    }).encode("utf-8")
    req = urllib.request.Request(
        "https://www.pgyer.com/apiv2/app/getCOSToken",
        data=payload,
        headers={"Content-Type": "application/x-www-form-urlencoded; charset=utf-8"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=20) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    if data.get("code") != 0 or "data" not in data:
        raise RuntimeError(f"Pgyer getCOSToken failed: code={data.get('code')} message={data.get('message')}")
    return data["data"]


def upload_pgyer(apk_path: Path, description: str, signing_dir: Path):
    """Uploads APK to Pgyer via official API v2 (getCOSToken -> COS multipart POST -> buildInfo poll)."""
    import json
    import time
    import urllib.parse
    import urllib.request

    if not apk_path.is_file():
        raise RuntimeError(f"APK not found: {apk_path}")
    api_key = load_pgyer_api_key(signing_dir)
    token_data = request_pgyer_cos_token(api_key, description)
    endpoint = token_data["endpoint"]
    build_key = token_data["key"]
    params = token_data["params"]

    curl_cmd = ["curl.exe", "-sS", "-o", os.devnull, "-w", "%{http_code}"]
    for k, v in params.items():
        curl_cmd += ["-F", f"{k}={v}"]
    curl_cmd += ["-F", f"file=@{apk_path}", endpoint]

    res = subprocess.run(curl_cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", check=True)
    http_code = res.stdout.strip()
    if http_code not in ("200", "201", "204"):
        raise RuntimeError(f"Pgyer COS upload failed: HTTP {http_code}")

    print(f"PGYER_COS_UPLOAD_OK http={http_code} polling buildInfo...")
    deadline = time.time() + 60.0
    while time.time() < deadline:
        qs = urllib.parse.urlencode({"_api_key": api_key, "buildKey": build_key})
        req = urllib.request.Request(f"https://www.pgyer.com/apiv2/app/buildInfo?{qs}", method="GET")
        with urllib.request.urlopen(req, timeout=20) as resp:
            info = json.loads(resp.read().decode("utf-8"))
        code = info.get("code")
        if code == 0 and isinstance(info.get("data"), dict):
            d = info["data"]
            summary = {
                "buildVersion": d.get("buildVersion", ""),
                "buildVersionNo": d.get("buildVersionNo", ""),
                "buildBuildVersion": d.get("buildBuildVersion", ""),
                "buildShortcutUrl": d.get("buildShortcutUrl", ""),
                "buildUpdated": d.get("buildUpdated", ""),
            }
            print("PGYER_PUBLISH_OK " + json.dumps(summary, ensure_ascii=False))
            return summary
        if code in (1246, 1247):
            time.sleep(2.0)
            continue
        raise RuntimeError(f"Pgyer buildInfo failed: code={code} message={info.get('message')}")
    raise RuntimeError("Pgyer buildInfo polling timed out after 60s")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--version", default="")
    ap.add_argument("--code", type=int, default=0)
    ap.add_argument("--out-dir", default="")
    ap.add_argument("--publish-pgyer", action="store_true")
    ap.add_argument("--description", default="")
    ap.add_argument("--description-file", default="")
    ap.add_argument("--upload-only", default="")
    args = ap.parse_args()

    tools_dir = Path(os.environ.get("TONGSHI_TOOLS_DIR", str(DEFAULT_TOOLS)))
    signing_dir = Path(os.environ.get("TONGSHI_SIGNING_DIR", str(DEFAULT_SIGNING)))

    desc = args.description
    if args.description_file:
        desc = Path(args.description_file).read_text(encoding="utf-8").strip()

    if args.upload_only:
        upload_pgyer(Path(args.upload_only), desc or "版本更新", signing_dir)
        return

    if not args.version or args.code <= 0:
        raise RuntimeError("Provide --version and --code (or use --upload-only <apk_path>).")

    out_dir = Path(args.out_dir) if args.out_dir else ROOT.parent / f"电能表速查-{args.version}"
    sync_version(args.version, args.code)
    apk = build_apk(args.version, args.code, out_dir, tools_dir, signing_dir)
    update_manifest_digest(apk)
    if args.publish_pgyer:
        upload_pgyer(apk, desc or f"v{args.version} 更新", signing_dir)


if __name__ == "__main__":
    main()
