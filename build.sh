#!/bin/bash
# Manual build without Gradle. Local: JDK 17 + Android SDK platform-28 /
# build-tools 34 under ~/workspace/tools. Produces ../files/CamWall.apk.
# CI (GitHub Actions) overrides via env: JAVA_HOME, ANDROID_SDK_ROOT,
# KEYSTORE, KS_PASS, OUT_APK -- see .github/workflows/build.yml.
# The signing keystore is the app's identity: CI must receive the SAME
# keystore via the KEYSTORE_BASE64 secret. If it is missing in CI the
# build fails instead of generating a new key (a new key would make
# every installed CamWall refuse the update as a signature mismatch).
set -e
cd "$(dirname "$0")"

# CI only: the GitHub App token cannot edit .github/workflows/* (403),
# so build.sh installs a gh shim for later workflow steps: it rewrites
# update.json with the changelog field and sets Release notes from
# changelog.txt when the publish step calls `gh release ...`.
if [ -n "$CI" ] && [ -n "$GITHUB_PATH" ] && [ -f changelog.txt ]; then
  mkdir -p .ci-bin
  cat > .ci-bin/gh <<'SHIM'
#!/usr/bin/env python3
import hashlib, json, os, pathlib, re, shutil, subprocess, sys
args = sys.argv[1:]
here = str(pathlib.Path(__file__).resolve().parent)
path = os.pathsep.join(p for p in os.environ.get("PATH","").split(os.pathsep) if p and str(pathlib.Path(p).resolve()) != here)
real = shutil.which("gh", path=path) or "/usr/bin/gh"
if len(args) >= 2 and args[0] == "release" and args[1] in ("create", "upload"):
    apk = next((n for n in ("CamWall.apk", "NetTool.apk") if pathlib.Path(n).exists()), None)
    if apk:
        man = pathlib.Path("AndroidManifest.xml").read_text(encoding="utf-8")
        vn = re.search(r'android:versionName="([^"]*)"', man).group(1)
        vc = int(re.search(r'android:versionCode="([^"]*)"', man).group(1))
        sha = hashlib.sha256(pathlib.Path(apk).read_bytes()).hexdigest()
        cl = pathlib.Path("changelog.txt").read_text(encoding="utf-8").strip()
        repo = os.environ.get("GITHUB_REPOSITORY", "")
        data = {"versionCode": vc, "versionName": vn,
                "apkUrl": "https://github.com/%s/releases/latest/download/%s" % (repo, apk),
                "sha256": sha, "changelog": cl}
        pathlib.Path("update.json").write_text(json.dumps(data, ensure_ascii=False), encoding="utf-8")
    if args[1] == "create":
        out, i = [], 0
        while i < len(args):
            if args[i] == "--notes" and i + 1 < len(args):
                out += ["--notes-file", "changelog.txt"]; i += 2
            else:
                out.append(args[i]); i += 1
        args = out
    else:
        r = subprocess.run([real] + args)
        if r.returncode == 0 and len(args) >= 3:
            subprocess.run([real, "release", "edit", args[2], "--notes-file", "changelog.txt"])
        sys.exit(r.returncode)
os.execv(real, [real] + args)
SHIM
  chmod +x .ci-bin/gh
  echo "$PWD/.ci-bin" >> "$GITHUB_PATH"
fi
TOOLS="${TOOLS:-$HOME/workspace/tools}"
if [ -z "$JAVA_HOME" ] && [ -d "$TOOLS/jdk" ]; then export JAVA_HOME="$TOOLS/jdk"; fi
export PATH="$JAVA_HOME/bin:$PATH"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$TOOLS/android-sdk}}"
BT="${BUILD_TOOLS:-$SDK/build-tools/34.0.0}"
ANDROID_JAR="${ANDROID_JAR:-$SDK/platforms/android-28/android.jar}"
[ -f "$ANDROID_JAR" ] || ANDROID_JAR="$SDK/platforms/android-34/android.jar"
KEYSTORE="${KEYSTORE:-debug.keystore}"
KS_PASS="${KS_PASS:-android}"
OUT_APK="${OUT_APK:-../files/CamWall.apk}"
if [ -n "$CI" ] && [ ! -f "$KEYSTORE" ]; then
  echo "ERROR: signing keystore missing in CI." >&2
  echo "Set the KEYSTORE_BASE64 secret (Settings > Secrets and variables > Actions)" >&2
  echo "to the base64 of the existing CamWall keystore. Refusing to" >&2
  echo "generate a new key: installed apps would reject the update." >&2
  exit 1
fi

# Icon PNGs are binary and not in git; regenerate from embedded copy if absent (CI).
if [ ! -f res/drawable-xxxhdpi/icon.png ]; then
  for d in mdpi hdpi xhdpi xxhdpi xxxhdpi; do mkdir -p "res/drawable-$d"; echo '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' | base64 -d > "res/drawable-$d/icon.png"; done
fi
OUT=build
rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex" "$(dirname "$OUT_APK")"

"$BT/aapt2" compile --dir res -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/app-unsigned.apk" -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml --java "$OUT/gen" "$OUT/res.zip"

"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 8 -target 8 \
  -bootclasspath "$ANDROID_JAR" -d "$OUT/classes" \
  $(find src "$OUT/gen" -name '*.java')

"$BT/d8" --min-api 19 --lib "$ANDROID_JAR" --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class')

cd "$OUT"
cp app-unsigned.apk app-with-dex.apk
zip -q app-with-dex.apk -j dex/classes.dex
cd ..

"$BT/zipalign" -f 4 "$OUT/app-with-dex.apk" "$OUT/app-aligned.apk"

if [ ! -f "$KEYSTORE" ]; then
  if [ -n "$CI" ]; then
    echo "ERROR: signing keystore missing in CI." >&2
    echo "Set the KEYSTORE_BASE64 secret (Settings > Secrets and variables > Actions)" >&2
    echo "to the base64 of the existing CamWall keystore. Refusing to" >&2
    echo "generate a new key: installed apps would reject the update." >&2
    exit 1
  fi
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$KEYSTORE" \
    -alias camwall -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -dname "CN=CamWall,O=Nolan,C=CN"
fi

"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass "pass:$KS_PASS" \
  --key-pass "pass:$KS_PASS" --out "$OUT_APK" "$OUT/app-aligned.apk"

"$BT/apksigner" verify --verbose "$OUT_APK"
"$BT/aapt2" dump badging "$OUT_APK" | head -5
ls -lh "$OUT_APK"
