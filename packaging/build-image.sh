#!/usr/bin/env bash
# Builds the image pgscrape:<version> from the JAR in target/, for this CPU. Needs `mvn verify` first.
# With --platform linux/amd64 or linux/arm64, builds it for that CPU instead.
# TODO(MISSING-07): where the image is published. Until that is known, it stays on this machine.
set -euo pipefail
cd "$(dirname "$0")/.."

version=$(sed -n 's|^  <version>\(.*\)</version>$|\1|p' pom.xml)
if [ ! -f "target/pgscrape-$version-all.jar" ]; then
  echo "target/pgscrape-$version-all.jar is missing: run mvn verify first" >&2
  exit 1
fi
docker build --file packaging/Dockerfile --build-arg "VERSION=$version" \
  --tag "pgscrape:$version" "$@" .
echo "Built pgscrape:$version"
