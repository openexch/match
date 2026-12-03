#!/usr/bin/env bash
# Install the pinned oras CLI into $1 (added to GITHUB_PATH when set). The tarball is checked against the sha256 pinned
# here, taken from the release's oras_<version>_checksums.txt; a mismatch refuses, it never installs an unverified tool.
set -euo pipefail

ORAS_VERSION=1.3.6
declare -A ORAS_SHA256=(
  [amd64]=66fb0ad7206f3f6fa77ed5b552049d364ccf4b50b1684554f731f76302b52ca0
  [arm64]=b84269e78dfc2d5329a4aab373da3200de95e6c138338cf6c66c10c0a3f248c1
)

DEST=${1:?usage: install-oras.sh <dir>}
case "$(uname -m)" in
  x86_64) ARCH=amd64 ;;
  aarch64) ARCH=arm64 ;;
  *) echo "install-oras.sh: no pinned oras for $(uname -m)" >&2; exit 1 ;;
esac

TARBALL="oras_${ORAS_VERSION}_linux_${ARCH}.tar.gz"
mkdir -p "$DEST"
curl -sfL --retry 3 -o "$DEST/$TARBALL" \
  "https://github.com/oras-project/oras/releases/download/v${ORAS_VERSION}/${TARBALL}"
echo "${ORAS_SHA256[$ARCH]}  $DEST/$TARBALL" | sha256sum --check --strict -
tar -xzf "$DEST/$TARBALL" -C "$DEST" oras
rm -f "$DEST/$TARBALL"
"$DEST/oras" version | grep -qx "Version: *${ORAS_VERSION}" || { echo "install-oras.sh: installed oras is not ${ORAS_VERSION}" >&2; exit 1; }
if [ -n "${GITHUB_PATH:-}" ]; then echo "$DEST" >> "$GITHUB_PATH"; fi
echo "oras ${ORAS_VERSION} (${ARCH}) installed in $DEST, sha256 verified"
