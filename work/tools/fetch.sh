#!/bin/bash
# Robust multi-mirror fetcher with checksum verification
BASE=/Users/lee/workspace/code/my-carplay/work
dl() {  # dl <output> <github-path> <expected-sha256>
  local out="$1" path="$2" sha="$3"
  for prefix in "https://ghfast.top/https://github.com" "https://gh-proxy.com/https://github.com" "https://ghproxy.net/https://github.com" "https://github.com"; do
    echo "== trying $prefix"
    curl -L --connect-timeout 15 --max-time 240 -C - -o "$out" "$prefix/$path" && break
  done
  echo "size: $(stat -f%z "$out" 2>/dev/null)"
  echo "sha256: $(shasum -a 256 "$out" 2>/dev/null | cut -d' ' -f1)"
  echo "expected: $sha"
  if [ "$(shasum -a 256 "$out" 2>/dev/null | cut -d' ' -f1)" = "$sha" ]; then echo "VERIFY OK"; else echo "VERIFY FAIL"; exit 1; fi
}
dl "$BASE/carup-analysis/CarUp-4.0-release.apk" "nobcdz/CarUp/releases/download/v4.0/CarUp-4.0-release.apk" "5c9ed2c98ad4d8608de5bea0b0c68b0f1414a745a5dc2b2ee38b96990266f495"
dl "$BASE/tools/uber-apk-signer-1.3.0.jar" "patrickfav/uber-apk-signer/releases/download/v1.3.0/uber-apk-signer-1.3.0.jar" "$(curl -sL --max-time 60 https://ghfast.top/https://github.com/patrickfav/uber-apk-signer/releases/download/v1.3.0/checksum-sha256.txt | grep 'uber-apk-signer-1.3.0.jar' | cut -d' ' -f1)"
echo ALL_DONE
