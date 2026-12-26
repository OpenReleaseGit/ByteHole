#!/usr/bin/env bash
# Run after changing a search site in src/main/resources/providers. Raises the list's version, which is what makes
# installed copies of ByteHole fetch the change once it is on main.
set -euo pipefail
cd "$(dirname "$0")/src/main/resources/providers"
version=$(sed -n 's/.*"version": *\([0-9]*\).*/\1/p' index.json 2>/dev/null || echo 0)
{
  printf '{\n  "version": %d,\n  "files": {\n' $((${version:-0} + 1))
  sha256sum -- *.yml | sed 's/^\([0-9a-f]*\) [ *]\(.*\)$/    "\2": "\1",/' | sed '$ s/,$//'
  printf '  }\n}\n'
} > index.new
mv index.new index.json
