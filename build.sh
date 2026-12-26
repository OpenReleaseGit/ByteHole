#!/usr/bin/env bash
# Builds dist/ByteHole.exe on Linux, macOS or WSL.
# Needs JDK 25, Maven, Go, Python 3 with pip, zip and unzip.
set -euo pipefail
cd "$(dirname "$0")"

JRE_VERSION=25.0.5.1
WINRES=github.com/tc-hib/go-winres@v0.3.3
VERSION=$(sed -n 's:.*<version>\(.*\)</version>.*:\1:p' pom.xml | head -1)

[ "${SKIP_TESTS:-}" ] && test_flag=-DskipTests || test_flag=
mvn -q $test_flag package

stage=target/stage
rm -rf "$stage"
mkdir -p "$stage/app/lib" "$stage/app/native" "$stage/unpacked" dist

mvn -q -Pwindows dependency:copy-dependencies -DincludeScope=runtime -DoutputDirectory="$PWD/$stage/jars"
cp target/bytehole.jar "$stage/app/lib/"
for jar in "$stage"/jars/*.jar; do
  case "$jar" in
    *libtorrent4j-windows*) unzip -qoj "$jar" '*.dll' -d "$stage/app/native" ;;
    *) cp "$jar" "$stage/app/lib/" ;;
  esac
done
cp -r licenses "$stage/app/"
(cd "$stage/app" && zip -q -9 -X -r "$OLDPWD/launcher/app.zip" . -FS)

# A ready-made Windows Java runtime, so no Windows machine is needed to build.
if [ ! -f target/runtime.zip ]; then
  pip download -q --no-deps --platform win_amd64 --only-binary=:all: "jdk4py==$JRE_VERSION" -d "$stage/jre"
  unzip -q "$stage"/jre/*.whl 'jdk4py/java-runtime/*' -d "$stage/unpacked"
  runtime="$stage/unpacked/jdk4py/java-runtime"
  find "$runtime/bin" -name '*.exe' ! -name 'javaw.exe' ! -name 'java.exe' -delete
  rm -rf "$runtime/include"
  (cd "$runtime" && zip -q -9 -X -r "$OLDPWD/target/runtime.zip" .)
fi
cp target/runtime.zip launcher/runtime.zip

cp launcher/icons/app.ico launcher/icons/file.ico "$stage/"
cat > "$stage/winres.json" <<JSON
{
  "RT_GROUP_ICON": { "#1": { "0000": "app.ico" }, "#2": { "0000": "file.ico" } },
  "RT_MANIFEST": { "#1": { "0409": {
    "identity": { "name": "ByteHole", "version": "$VERSION.0" }, "description": "ByteHole",
    "minimum-os": "win10", "execution-level": "as invoker", "dpi-awareness": "per monitor v2", "long-path-aware": true } } },
  "RT_VERSION": { "#1": { "0000": {
    "fixed": { "file_version": "$VERSION.0", "product_version": "$VERSION.0" },
    "info": { "0409": { "FileDescription": "ByteHole", "ProductName": "ByteHole", "FileVersion": "$VERSION",
      "ProductVersion": "$VERSION", "OriginalFilename": "ByteHole.exe" } } } } }
}
JSON
go run "$WINRES" make --in "$stage/winres.json" --out launcher/rsrc --arch amd64
(cd launcher && CGO_ENABLED=0 GOOS=windows GOARCH=amd64 go build -trimpath -ldflags "-s -w -H windowsgui" -o ../dist/ByteHole.exe .)
ls -lh dist/ByteHole.exe
