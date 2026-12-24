"""One-command release script for 电能表速查 (lives inside repo; zero secrets hardcoded).

Usage:
  python scripts/release.py --version 3.3.3 --code 33 --publish-all --description-file 更新日志.txt
  python scripts/release.py --version 3.3.3 --code 33 [--publish-github] [--publish-pgyer] [--usage-guide README.md] [--dry-run]
  python scripts/release.py --upload-only path/to/app.apk [--version 3.3.3] [--publish-all] [--description-file 更新日志.txt]

Environment variables (for CI / local release, never stored in git or APK):
  TONGSHI_KEY_PASSWORD  Keystore password (or read from signing/release.properties outside git)
  PGYER_API_KEY         Optional Pgyer _api_key for --publish-pgyer / --publish-all API upload
  TONGSHI_TOOLS_DIR     Path to JDK/buildtools/platform/zxing-core directory
  TONGSHI_SIGNING_DIR   Path to signing/ directory (outside git)
"""
from pathlib import Path
import argparse, hashlib, json, os, re, shutil, subprocess, sys, time, urllib.parse, urllib.request, zipfile

sys.stdout.reconfigure(encoding="utf-8", errors="replace")
ROOT = Path(__file__).resolve().parent.parent
DEFAULT_TOOLS = Path(r"C:\Users\Administrator.DESKTOP-4R3JBU3\Documents\Codex\2026-10-06\new-chat\work\tools")
DEFAULT_SIGNING = Path(r"C:\Users\Administrator.DESKTOP-4R3JBU3\Documents\Codex\2026-10-06\new-chat\outputs\TongshiLookup\signing")
GITHUB_REPO = "qqpeoij/StateGrid-Meter-Lookup"
CDN_PURGE_URL = f"https://purge.jsdelivr.net/gh/{GITHUB_REPO}@main/update.json"
BINARY_SUFFIXES = {".apk", ".zip", ".jks", ".keystore", ".png", ".jpg", ".jpeg", ".webp", ".gif", ".ico", ".jar", ".class", ".dex", ".so", ".ttf", ".otf"}
SECRET_PATTERNS = [
    ("PGYER_API_KEY assignment", re.compile(r"PGYER_API_KEY\s*=\s*[A-Za-z0-9]{16,}")),
    ("PGYER_APP_KEY assignment", re.compile(r"PGYER_APP_KEY\s*=\s*[A-Za-z0-9]{16,}")),
    ("storePassword assignment", re.compile(r"storePassword\s*=\s*\S+")),
    ("GitHub classic token", re.compile(r"ghp_[A-Za-z0-9]{20,}")),
    ("GitHub fine-grained token", re.compile(r"github_pat_[A-Za-z0-9_]{20,}")),
    ("Tencent SecretId", re.compile(r"AKID[A-Za-z0-9]{20,}")),
    ("Baidu API/Secret Key assignment", re.compile(r"(?i)(baidu[_-]?(api|secret)[_-]?key)\s*[:=]\s*['\"]?[A-Za-z0-9]{16,}")),
]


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


RAPIDOCR_AAR_URL = "https://github.com/RapidAI/RapidOcrAndroidOnnx/releases/download/1.3.0/OcrLibrary-1.3.0-release.aar"
RAPIDOCR_ASSETS = (
    "ch_PP-OCRv3_det_infer.onnx",
    "ch_ppocr_mobile_v2.0_cls_infer.onnx",
    "ch_PP-OCRv3_rec_infer.onnx",
    "ppocr_keys_v1.txt",
)
RAPIDOCR_ABIS = ("arm64-v8a", "armeabi-v7a")
RAPIDOCR_LIBS = ("libonnxruntime.so", "libRapidOcr.so")


def ensure_rapidocr_aar(tools_dir: Path) -> Path:
    """Returns local RapidOCR 1.3.0 AAR outside git, downloading it once if missing."""
    aar = tools_dir / "rapidocr-1.3.0/OcrLibrary-1.3.0-release.aar"
    if aar.is_file() and aar.stat().st_size > 10_000_000:
        return aar
    aar.parent.mkdir(parents=True, exist_ok=True)
    print(f"RAPIDOCR_DOWNLOADING {RAPIDOCR_AAR_URL}", flush=True)
    urllib.request.urlretrieve(RAPIDOCR_AAR_URL, str(aar))
    if not aar.is_file() or aar.stat().st_size < 10_000_000:
        raise RuntimeError(f"Failed to download valid RapidOCR AAR to {aar}")
    return aar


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

    rapidocr_aar = ensure_rapidocr_aar(tools_dir)
    with zipfile.ZipFile(rapidocr_aar, "r") as aar_zip:
        for asset_name in RAPIDOCR_ASSETS:
            entry = f"assets/{asset_name}"
            (merged_assets / asset_name).write_bytes(aar_zip.read(entry))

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
        with zipfile.ZipFile(rapidocr_aar, "r") as aar_zip:
            for abi in RAPIDOCR_ABIS:
                for lib in RAPIDOCR_LIBS:
                    z.writestr(f"lib/{abi}/{lib}", aar_zip.read(f"jni/{abi}/{lib}"))
    print(f"RAPIDOCR_BUNDLED models={len(RAPIDOCR_ASSETS)} abis={','.join(RAPIDOCR_ABIS)}")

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
    size_mb = apk.stat().st_size / (1024 * 1024)
    print(f"APK_BUILT {apk.name} size={apk.stat().st_size} bytes ({size_mb:.2f} MB)")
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
        curl_cmd += ["--form-string", f"{k}={v}"]
    upload_path = apk_path
    temp_ascii_apk = None
    try:
        apk_path.name.encode("ascii")
    except UnicodeEncodeError:
        temp_ascii_apk = apk_path.parent / f".upload-{int(time.time())}.apk"
        shutil.copyfile(apk_path, temp_ascii_apk)
        upload_path = temp_ascii_apk
    curl_cmd += ["-F", f"file=@{upload_path}", endpoint]

    try:
        res = subprocess.run(curl_cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", check=True)
    finally:
        if temp_ascii_apk is not None and temp_ascii_apk.exists():
            temp_ascii_apk.unlink(missing_ok=True)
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


def run_security_scan(root: Path):
    """Scans git-tracked text files for secret patterns and ensures pgyer-local.properties is absent."""
    local_props = root / "app/src/main/assets/pgyer-local.properties"
    if local_props.exists():
        raise RuntimeError(f"SECURITY_CHECK_FAILED: {local_props} must not exist inside repo")

    res = subprocess.run(
        ["git", "ls-files"],
        cwd=root,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=True,
    )
    hits = []
    for rel in res.stdout.splitlines():
        rel = rel.strip()
        if not rel:
            continue
        p = root / rel
        if not p.is_file() or p.suffix.lower() in BINARY_SUFFIXES:
            continue
        try:
            content = p.read_text(encoding="utf-8", errors="ignore")
        except OSError:
            continue
        for label, pattern in SECRET_PATTERNS:
            if pattern.search(content):
                hits.append(f"{rel}: {label}")
    if hits:
        raise RuntimeError("SECURITY_CHECK_FAILED:\n  - " + "\n  - ".join(hits))
    print("SECURITY_CHECK_CLEAN (0 secret hits)")


def write_sha256_file(apk_path: Path, out_dir: Path, version: str) -> Path:
    """Writes both Chinese and ASCII-safe SHA-256 digest files into out_dir."""
    sha = hashlib.sha256(apk_path.read_bytes()).hexdigest()
    size = apk_path.stat().st_size
    content = (
        f"File: {apk_path.name}\n"
        f"Version: v{version}\n"
        f"Size: {size} bytes\n"
        f"SHA-256: {sha}\n"
    )
    out_dir.mkdir(parents=True, exist_ok=True)
    zh_path = out_dir / f"电能表速查-{version}-SHA256.txt"
    ascii_path = out_dir / f"TongshiLookup-v{version}-SHA256.txt"
    zh_path.write_text(content, encoding="utf-8")
    ascii_path.write_text(content, encoding="utf-8")
    print(f"SHA256_WRITTEN {ascii_path.name} ({sha})")
    return ascii_path


def _run_cmd(cmd, cwd: Path = ROOT, check: bool = True):
    p = subprocess.run(
        [str(x) for x in cmd],
        cwd=cwd,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    if check and p.returncode != 0:
        detail = (p.stdout or "").strip()
        err = (p.stderr or "").strip()
        raise RuntimeError(f"Command failed ({p.returncode}): {' '.join(str(x) for x in cmd)}\n{detail}\n{err}".strip())
    return p


def purge_jsdelivr_cdn(url: str = CDN_PURGE_URL):
    try:
        req = urllib.request.Request(url, method="GET")
        with urllib.request.urlopen(req, timeout=20) as resp:
            body = resp.read().decode("utf-8", errors="replace").strip()
        print(f"CDN_PURGED status={resp.status} body={body[:200]}")
    except Exception as exc:
        print(f"CDN_PURGE_WARN {exc}")


def publish_github_release(
    version: str,
    apk_path: Path,
    out_dir: Path,
    description: str,
    description_file: str,
    usage_guide: str,
    dry_run: bool = False,
):
    """Runs security scan, tags & pushes main, archives source zip, publishes GitHub Release, purges CDN."""
    run_security_scan(ROOT)

    auth = _run_cmd(["gh", "auth", "status"], check=False)
    if auth.returncode != 0:
        raise RuntimeError("GitHub CLI not authenticated. Run `gh auth login` first.")
    print("GH_AUTH_OK")

    tag = f"v{version}"
    apk_asset = out_dir / f"TongshiLookup-v{version}.apk"
    sha_asset = out_dir / f"TongshiLookup-v{version}-SHA256.txt"
    src_zh = out_dir / f"电能表速查-{version}-源码.zip"
    src_asset = out_dir / f"TongshiLookup-v{version}-source.zip"
    guide_asset = out_dir / f"TongshiLookup-v{version}-usage-guide.txt"
    notes_file = out_dir / f"电能表速查-{version}-更新日志.txt"

    if dry_run:
        dirty = _run_cmd(["git", "status", "--porcelain"]).stdout.strip()
        exists = _run_cmd(["gh", "release", "view", tag], check=False).returncode == 0
        print(f"GITHUB_DRY_RUN tag={tag} repo={GITHUB_REPO} release_exists={exists}")
        print(f"GITHUB_DRY_RUN git_dirty={bool(dirty)} will_commit={bool(dirty)}")
        print(f"GITHUB_DRY_RUN apk_source={apk_path} exists={apk_path.is_file()}")
        print(f"GITHUB_DRY_RUN assets={[apk_asset.name, sha_asset.name, src_asset.name, guide_asset.name]}")
        print(f"GITHUB_DRY_RUN purge_url={CDN_PURGE_URL}")
        return

    if not apk_path.is_file():
        raise RuntimeError(f"APK not found: {apk_path}")
    out_dir.mkdir(parents=True, exist_ok=True)

    # Stage APK and SHA-256
    if apk_path.resolve() != apk_asset.resolve():
        shutil.copyfile(apk_path, apk_asset)
    write_sha256_file(apk_path, out_dir, version)

    # Prepare release notes
    notes_text = description.strip()
    if description_file:
        notes_text = Path(description_file).read_text(encoding="utf-8").strip()
    if not notes_text:
        if notes_file.is_file():
            notes_text = notes_file.read_text(encoding="utf-8").strip()
        else:
            notes_text = f"电能表速查 v{version} 更新"
    notes_file.write_text(notes_text + "\n", encoding="utf-8")

    # Prepare usage guide
    if usage_guide:
        shutil.copyfile(Path(usage_guide), guide_asset)
    elif (ROOT / "README.md").is_file():
        shutil.copyfile(ROOT / "README.md", guide_asset)
    else:
        guide_asset.write_text(notes_text + "\n", encoding="utf-8")

    # Commit & push if dirty, tag & push
    dirty = _run_cmd(["git", "status", "--porcelain"]).stdout.strip()
    if dirty:
        _run_cmd(["git", "add", "-A"])
        _run_cmd(["git", "commit", "-m", f"release: {tag}"])
        print(f"GIT_COMMITTED release: {tag}")
    _run_cmd(["git", "tag", "-f", tag])
    _run_cmd(["git", "push", "origin", "main"])
    _run_cmd(["git", "push", "origin", tag, "--force"])
    print(f"GIT_PUSHED main + {tag}")

    # Export clean source zip from tagged commit
    _run_cmd(["git", "archive", "--format=zip", f"--output={src_zh}", tag])
    shutil.copyfile(src_zh, src_asset)
    print(f"SOURCE_ARCHIVE_OK {src_asset.name}")

    # Create or update GitHub Release
    assets = [str(apk_asset), str(sha_asset), str(src_asset), str(guide_asset)]
    exists = _run_cmd(["gh", "release", "view", tag], check=False).returncode == 0
    title = f"电能表速查 {tag}"
    if exists:
        _run_cmd(["gh", "release", "upload", tag, *assets, "--clobber"])
        _run_cmd(["gh", "release", "edit", tag, "--title", title, "--notes-file", str(notes_file)])
        print(f"GITHUB_RELEASE_UPDATED https://github.com/{GITHUB_REPO}/releases/tag/{tag}")
    else:
        _run_cmd(["gh", "release", "create", tag, *assets, "--title", title, "--notes-file", str(notes_file)])
        print(f"GITHUB_RELEASE_CREATED https://github.com/{GITHUB_REPO}/releases/tag/{tag}")

    purge_jsdelivr_cdn()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--version", default="")
    ap.add_argument("--code", type=int, default=0)
    ap.add_argument("--out-dir", default="")
    ap.add_argument("--publish-pgyer", action="store_true")
    ap.add_argument("--publish-github", action="store_true")
    ap.add_argument("--publish-all", action="store_true", help="Publish to both GitHub Release and Pgyer")
    ap.add_argument("--usage-guide", default="")
    ap.add_argument("--description", default="")
    ap.add_argument("--description-file", default="")
    ap.add_argument("--upload-only", default="")
    ap.add_argument("--dry-run", action="store_true", help="Verify security scan, gh auth, and Pgyer token without mutating/uploading")
    args = ap.parse_args()

    do_github = args.publish_github or args.publish_all
    do_pgyer = args.publish_pgyer or args.publish_all

    tools_dir = Path(os.environ.get("TONGSHI_TOOLS_DIR", str(DEFAULT_TOOLS)))
    signing_dir = Path(os.environ.get("TONGSHI_SIGNING_DIR", str(DEFAULT_SIGNING)))

    desc = args.description
    if args.description_file:
        desc = Path(args.description_file).read_text(encoding="utf-8").strip()

    if args.dry_run:
        if not do_github and not do_pgyer:
            run_security_scan(ROOT)
            print("DRY_RUN_OK (no publish flags set)")
            return
        out_dir = Path(args.out_dir) if args.out_dir else (ROOT.parent / f"电能表速查-{args.version}" if args.version else ROOT.parent)
        apk_candidate = Path(args.upload_only) if args.upload_only else (out_dir / f"电能表速查-{args.version}.apk" if args.version else Path(""))
        if do_github:
            if not args.version:
                raise RuntimeError("--version is required with --publish-github / --publish-all")
            publish_github_release(args.version, apk_candidate, out_dir, desc, args.description_file, args.usage_guide, dry_run=True)
        if do_pgyer:
            api_key = load_pgyer_api_key(signing_dir)
            token_data = request_pgyer_cos_token(api_key, desc or (f"v{args.version} 更新" if args.version else "版本更新"))
            host = urllib.parse.urlparse(token_data["endpoint"]).netloc
            print(f"PGYER_COSTOKEN_OK endpoint_host={host} params_count={len(token_data.get('params', {}))}")
        print("DRY_RUN_OK")
        return

    if args.upload_only:
        apk_path = Path(args.upload_only)
        if not do_github and not do_pgyer:
            do_pgyer = True
        if do_github:
            if not args.version:
                raise RuntimeError("--version is required when using --upload-only with --publish-github / --publish-all")
            out_dir = Path(args.out_dir) if args.out_dir else ROOT.parent / f"电能表速查-{args.version}"
            publish_github_release(args.version, apk_path, out_dir, desc, args.description_file, args.usage_guide, dry_run=False)
        if do_pgyer:
            upload_pgyer(apk_path, desc or (f"v{args.version} 更新" if args.version else "版本更新"), signing_dir)
        return

    if not args.version or args.code <= 0:
        raise RuntimeError("Provide --version and --code (or use --upload-only <apk_path>).")

    out_dir = Path(args.out_dir) if args.out_dir else ROOT.parent / f"电能表速查-{args.version}"
    sync_version(args.version, args.code)
    apk = build_apk(args.version, args.code, out_dir, tools_dir, signing_dir)
    update_manifest_digest(apk)
    if do_github:
        publish_github_release(args.version, apk, out_dir, desc, args.description_file, args.usage_guide, dry_run=False)
    if do_pgyer:
        upload_pgyer(apk, desc or f"v{args.version} 更新", signing_dir)


if __name__ == "__main__":
    main()
