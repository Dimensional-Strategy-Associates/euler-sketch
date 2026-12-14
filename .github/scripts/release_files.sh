#!/usr/bin/env bash
# Gathers the files of a release from the artifacts of a build.
#
#   release_files.sh <artifacts folder> <output folder> <version>
#
# Each artifact is a folder of files. Several hold the same file (the core jar comes with every
# Spark build, the pure Python wheel with every platform's wheels), which is kept once. The
# PostgreSQL archives get the version in their names, which the snapshot build leaves out. The
# output also gets BUILD-INFO.txt and SHA256SUMS.
set -euo pipefail
artifacts="$1"; out="$2"; version="$3"
mkdir -p "$out"
find "$artifacts" -type f ! -name BUILD-INFO.txt | sort | while IFS= read -r file; do
  name="$(basename "$file")"
  case "$name" in
    eulersketch-postgres-pg*) name="eulersketch-postgres-$version-${name#eulersketch-postgres-}" ;;
  esac
  if [ ! -e "$out/$name" ]; then cp "$file" "$out/$name"; fi
done
cp "$artifacts/build-info/BUILD-INFO.txt" "$out/BUILD-INFO.txt"
# Every file must carry the version: a file that does not was built from other sources.
for file in "$out"/eulersketch*; do
  case "$(basename "$file")" in
    *"$version"*) ;;
    *) echo "not version $version: $file" >&2; exit 1 ;;
  esac
done
(cd "$out" && sha256sum -- * > SHA256SUMS)
ls -l "$out"
