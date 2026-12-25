#!/usr/bin/env bash
# Builds, checks and publishes one release of xnotes DAV.
#   tools/release.sh --dry-run 0.9.14-dav2 "What changed"   build and check only; nothing is kept or sent
#   tools/release.sh 0.9.14-dav2 "What changed"             the same, then commit, tag, push and publish on GitHub
set -euo pipefail
cd "$(dirname "$0")/.."

dry=0; [[ "${1:-}" == --dry-run ]] && { dry=1; shift; }
version="${1:?usage: tools/release.sh [--dry-run] VERSION NOTES}"
notes="${2:?say what changed}"
[[ "$version" =~ ^[0-9]+(\.[0-9]+)+-dav[0-9]+$ ]] || { echo "Version must look like 0.9.14-dav2"; exit 1; }

branch=webdav remote=fork repo=SynthSyntax/xnotes-android package=com.xnotes.dav tag="v$version"
gradle_file=app/build.gradle.kts
# The certificate every device already trusts. Another key could not update them.
cert="$(cat tools/release-cert.sha256)"
# Named outright: a newer Java set system-wide cannot run this Gradle.
export JAVA_HOME="$HOME/Android/jdk" ANDROID_HOME="$HOME/Android/Sdk"
bt="$ANDROID_HOME/build-tools/36.0.0"
fail() { echo "STOPPED: $*" >&2; exit 1; }
code_in() { sed -nE 's/^ *versionCode = ([0-9]+).*/\1/p'; }

[[ -f keystore.properties ]] || fail "keystore.properties is missing, so the app cannot be signed"
git rev-parse -q --verify "refs/tags/$tag" >/dev/null && fail "$tag already exists"
if (( ! dry )); then
    [[ "$(git branch --show-current)" == "$branch" ]] || fail "switch to the $branch branch first"
    [[ -z "$(git status --porcelain)" ]] || fail "there are uncommitted changes"
    [[ "$(git remote get-url --push "$remote" 2>/dev/null)" == "https://github.com/$repo.git" ]] || fail "the '$remote' remote is not $repo"
    gh auth status >/dev/null 2>&1 || fail "sign in with: gh auth login"
fi

# The app only puts its page where an older number is, so a page changed since it was numbered would never arrive.
page=app/src/main/assets/viewer
if (( ! dry )) && [[ "$(git log -1 --format=%H -- $page)" != "$(git log -1 --format=%H -- $page/VERSION)" ]]; then
    fail "the notes page changed since it was numbered; publish it first: tools/page.py publish"
fi

# One above the highest number ever released, whatever a merge from upstream left in the file.
code="$(code_in < $gradle_file)"
while read -r t; do
    c="$(git show "$t:$gradle_file" | code_in)"; (( c > code )) && code=$c
done < <(git tag -l 'v*-dav*')
code=$((code + 1))

saved="$(mktemp)"; cp $gradle_file "$saved"; box="xnotes-release-$$"; kept=0
cleanup() {
    (( kept )) || cp "$saved" $gradle_file
    rm -f "$saved"; docker rm -f "$box" >/dev/null 2>&1 || true
}
trap cleanup EXIT
sed -i -E "s/^( *versionCode = ).*/\1$code/; s/^( *versionName = ).*/\1\"$version\"/" $gradle_file

echo "== $version (build $code): starting a throwaway WebDAV server"
docker build -q -t xnotes-davtest tools/davtest >/dev/null
docker run -d --name "$box" -p 127.0.0.1::80 xnotes-davtest >/dev/null
port="$(docker port "$box" 80/tcp | head -1 | sed 's/.*://')"
export XNOTES_DAV_URL="http://127.0.0.1:$port/webdav" XNOTES_DAV_USER=test XNOTES_DAV_PASSWORD=secret
for _ in {1..20}; do curl -sf -o /dev/null -u test:secret -X PROPFIND -H 'Depth: 0' "$XNOTES_DAV_URL/" && break; sleep 0.5; done

echo "== tests and signed build"
results=app/build/test-results/testDebugUnitTest
rm -rf "$results"
# --rerun: Gradle would otherwise hand back the last results, which say nothing about this server.
./gradlew --console=plain -q :app:testDebugUnitTest --rerun :app:assembleRelease || fail "the tests or the build failed"
python3 -I - "$results" <<'PY' || fail "the tests did not all run and pass"
import sys, glob, xml.etree.ElementTree as E
n = bad = skipped = dav = 0
for f in glob.glob(sys.argv[1] + "/*.xml"):
    r = E.parse(f).getroot(); g = lambda k: int(r.get(k, 0))
    n += g("tests"); bad += g("failures") + g("errors"); skipped += g("skipped")
    if r.get("name", "").endswith("WebDavCloudTest"): dav = g("tests")
print(f"   {n} tests, {bad} failed, {skipped} skipped, {dav} against the WebDAV server")
sys.exit(0 if n > 2000 and dav and not bad and not skipped else 1)
PY

echo "== checking the APK"
apk=app/build/outputs/apk/release/app-release.apk
"$bt/apksigner" verify --print-certs "$apk" | grep -qi "SHA-256 digest: $cert" || fail "signed with the wrong key"
badging="$("$bt/aapt2" dump badging "$apk")"
grep -q "^package: name='$package' versionCode='$code' versionName='$version'" <<<"$badging" || fail "wrong package or version in the APK"
mkdir -p "$HOME/Android/out"

if (( dry )); then echo "Dry run passed: $version (build $code). Nothing was committed or published."; exit 0; fi

send="$(mktemp -d)"; name="xnotes-dav-$version.apk"
cp "$apk" "$send/$name"; cp "$apk" "$HOME/Android/out/$name"
# What "Update app" reads. A backslash would start an escape in this format, and a new line another entry.
printf 'code=%s\nversion=%s\nsha256=%s\nsize=%s\nnotes=%s\n' "$code" "$version" "$(sha256sum "$apk" | cut -d' ' -f1)" \
    "$(stat -c %s "$apk")" "$(tr '\n\\' ' /' <<<"$notes")" > "$send/newest.properties"

echo "== publishing on GitHub"
git add $gradle_file
git commit -qm "Release $version"
kept=1
git tag -a "$tag" -m "$notes"
trap 'echo "STOPPED after committing $tag. Finish by hand with the git push and gh release lines at the end of tools/release.sh; the files are in $send" >&2' ERR
git push -q "$remote" "$branch" "refs/tags/$tag"
gh release create "$tag" "$send/$name" "$send/newest.properties" --repo "$repo" --title "xnotes DAV $version" --notes "$notes" --latest

# As the app will see it, from GitHub and signed in to nothing.
page="https://github.com/$repo/releases"
curl -fsSL --retry 5 --retry-all-errors "$page/latest/download/newest.properties" | cmp - "$send/newest.properties"
curl -fsSL --retry 5 --retry-all-errors "$page/download/$tag/$name" | cmp - "$apk"
rm -rf "$send"
echo "Published $version. Tap Update app on the About page."
