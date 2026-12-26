#!/usr/bin/env bash
# Builds dist/ByteHole-Setup.exe, the installer, on Linux, macOS or WSL.
# Needs JDK 25, Maven, Go, Python 3 with pip, zip and unzip.
set -euo pipefail
cd "$(dirname "$0")"

JRE_VERSION=25.0.5.1
PYTHON_EMBED_VERSION=3.12.10
PYTHON_EMBED_URL="https://www.python.org/ftp/python/${PYTHON_EMBED_VERSION}/python-${PYTHON_EMBED_VERSION}-embed-amd64.zip"
WINRES=github.com/tc-hib/go-winres@v0.3.3
VERSION=$(sed -n 's:.*<version>\(.*\)</version>.*:\1:p' pom.xml | head -1)

[ "${SKIP_TESTS:-}" ] && test_flag=-DskipTests || test_flag=
mvn -q $test_flag package

stage=target/stage
rm -rf "$stage"
mkdir -p "$stage/app/lib" "$stage/app/native" "$stage/unpacked" "$stage/payload" dist

mvn -q -Pwindows dependency:copy-dependencies -DincludeScope=runtime -DoutputDirectory="$PWD/$stage/jars"
cp target/bytehole.jar "$stage/app/lib/"
for jar in "$stage"/jars/*.jar; do
  case "$jar" in
    *libtorrent4j-windows*) unzip -qoj "$jar" '*.dll' -d "$stage/app/native" ;;
    *) cp "$jar" "$stage/app/lib/" ;;
  esac
done
cp -r licenses "$stage/app/"
# What the uninstaller takes the changes in Windows back with.
cp src/main/resources/overdrive.ps1 src/main/resources/security.ps1 launcher/undo.ps1 "$stage/app/"
cp src/main/resources/web/fonts/*.ttf launcher/setup/

# A ready-made Windows Java runtime, so no Windows machine is needed to build.
if [ ! -f target/runtime.zip ]; then
  pip download -q --no-deps --platform win_amd64 --only-binary=:all: "jdk4py==$JRE_VERSION" -d "$stage/jre"
  unzip -q "$stage"/jre/*.whl 'jdk4py/java-runtime/*' -d "$stage/unpacked"
  runtime="$stage/unpacked/jdk4py/java-runtime"
  find "$runtime/bin" -name '*.exe' ! -name 'javaw.exe' ! -name 'java.exe' -delete
  rm -rf "$runtime/include"
  (cd "$runtime" && zip -q -9 -X -r "$OLDPWD/target/runtime.zip" .)
fi

# Official Windows embeddable Python 3 runtime for qBittorrent-compatible search plugins.
if [ ! -f target/python-embed.zip ]; then
  curl -fsSL "$PYTHON_EMBED_URL" -o target/python-embed.zip
fi

cp launcher/icons/app.ico launcher/icons/file.ico "$stage/"

# program NAME DESCRIPTION [TAGS] [PACKAGE] compiles one of the programs in launcher/.
program() {
  cat > "$stage/winres.json" <<JSON
{
  "RT_GROUP_ICON": { "#1": { "0000": "app.ico" }, "#2": { "0000": "file.ico" } },
  "RT_MANIFEST": { "#1": { "0409": {
    "identity": { "name": "ByteHole", "version": "$VERSION.0" }, "description": "$2",
    "minimum-os": "win10", "execution-level": "as invoker", "dpi-awareness": "per monitor v2", "long-path-aware": true } } },
  "RT_VERSION": { "#1": { "0000": {
    "fixed": { "file_version": "$VERSION.0", "product_version": "$VERSION.0" },
    "info": { "0409": { "FileDescription": "$2", "ProductName": "ByteHole", "FileVersion": "$VERSION",
      "ProductVersion": "$VERSION", "OriginalFilename": "$1.exe" } } } } }
}
JSON
  go run "$WINRES" make --in "$stage/winres.json" --out "launcher/${4:-.}/rsrc" --arch amd64
  (cd launcher && CGO_ENABLED=0 GOOS=windows GOARCH=amd64 go build -trimpath -tags "${3:-}" \
    -ldflags "-s -w -H windowsgui -X main.version=$VERSION" -o "../dist/$1.exe" "${4:-.}")
}

# The installer is the same program carrying the finished app.
program ByteHoleGuard "ByteHole Guard" "" ./guard
mv dist/ByteHoleGuard.exe "$stage/app/"
program ByteHole ByteHole
cp dist/ByteHole.exe "$stage/payload/"
cp -r "$stage/app" "$stage/payload/"
unzip -q target/runtime.zip -d "$stage/payload/runtime"
unzip -q target/python-embed.zip -d "$stage/payload/python"
(cd "$stage/payload" && zip -q -9 -X -r "$OLDPWD/launcher/payload.zip" . -FS)
program ByteHole-Setup "ByteHole Setup" setup
ls -lh dist/ByteHole-Setup.exe
