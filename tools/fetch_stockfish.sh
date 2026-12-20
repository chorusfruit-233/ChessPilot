#!/usr/bin/env bash
# Prepare the Stockfish sources and single SFNNv16 net for the NDK build.
# A release source archive already contains both and needs no network access.
set -euo pipefail
SF_TAG="${1:-sf_19}"
SF19_COMMIT="edb0d9db6731067ec50ce619ff372b463bc4dd5d"
NET="nn-1a298aa575a0.nnue"
NET_SHA256="1a298aa575a085434d29027978dc36867fe9c5bcea9376654b7a8eba1e52dfc2"
HERE="$(cd "$(dirname "$0")" && pwd)"
ENGINE="$HERE/../app/src/main/cpp/stockfish"

if [ ! -d "$ENGINE" ]; then
  git clone --depth 1 --branch "$SF_TAG" https://github.com/official-stockfish/Stockfish.git "$ENGINE"
fi
if [ "$SF_TAG" = sf_19 ] && [ -e "$ENGINE/.git" ] &&
    [ "$(git -C "$ENGINE" rev-parse HEAD)" != "$SF19_COMMIT" ]; then
  echo "Stockfish source differs from sf_19. Check $ENGINE or specify the intended tag." >&2
  exit 1
fi

verify_network() {
  local file="$1" checksum
  [ -f "$file" ] && [ "$(wc -c < "$file" | tr -d ' ')" = 98511183 ] || return 1
  if command -v sha256sum >/dev/null; then
    checksum=$(sha256sum < "$file")
  else
    checksum=$(shasum -a 256 < "$file")
  fi
  [ "${checksum%% *}" = "$NET_SHA256" ]
}

destination="$ENGINE/src/$NET"
if ! verify_network "$destination"; then
  echo "Downloading the Stockfish 19 network $NET ..."
  temporary=$(mktemp "$destination.XXXXXX")
  trap 'rm -f -- "$temporary"' EXIT
  curl -fL --retry 3 --retry-all-errors --connect-timeout 15 --max-time 300 \
    -o "$temporary" "https://tests.stockfishchess.org/api/nn/$NET"
  if ! verify_network "$temporary"; then
    echo "Stockfish network length or SHA-256 mismatch" >&2
    exit 1
  fi
  mv "$temporary" "$destination"
fi
echo "$NET verified. CMake embeds this network into libstockfish.so."
