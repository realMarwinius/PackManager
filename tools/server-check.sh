#!/usr/bin/env bash
# Runs ServerCheck against a real Paper version: tools/server-check.sh 1.21.11
# The server is only unpacked, not started.
set -euo pipefail
version=$1
root=$(cd "$(dirname "$0")/.." && pwd)
work=$root/build/server-check/$version
mkdir -p "$work" && cd "$work"
url=$(curl -fsSL -A "PackManager-CI (github.com/realMarwinius/PackManager)" \
  "https://fill.papermc.io/v3/projects/paper/versions/$version/builds/latest" | python3 -c 'import json,sys;print(json.load(sys.stdin)["downloads"]["server:default"]["url"])')
[ -f paper.jar ] || curl -fsSL -A PackManager-CI -o paper.jar "$url"
java -Dpaperclip.patchonly=true -jar paper.jar > patch.log || { tail -20 patch.log; exit 1; }
cp=$(find "$work/versions" "$work/libraries" -name '*.jar' | tr '\n' ':')$root/build/classes/java/main
# Does the whole plugin still compile against this version?
mkdir -p plugin out && javac -nowarn -proc:none -d plugin -cp "$cp" $(find "$root/src/main/java" -name "*.java")
javac -nowarn -d out -cp "$cp" "$root/tools/ServerCheck.java"
java -cp "out:$cp" ServerCheck "${@:2}"
