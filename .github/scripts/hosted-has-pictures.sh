#!/bin/sh
# Whether the hosted connector has every picture of this checkout, as it is here: titles give their pictures' addresses
# there (README, "What it says of its titles"), so a release is for everyone only once it does. It marks a picture as
# kept for good only under that very picture's address, whose v= is the start of its SHA-256.
#   hosted-has-pictures.sh [base, https://archive.couchdog.tv/pictures by default]
set -eu
base=${1:-https://archive.couchdog.tv/pictures}
missing=0
for file in src/main/resources/pictures/*.jpg; do
    name=$(basename "$file")
    v=$(sha256sum "$file" | cut -c1-8)
    if ! curl -sS --fail --retry 3 --max-time 30 -o /dev/null -D - "$base/$name?v=$v" 2>/dev/null | grep -qi '^cache-control:.*immutable'; then
        echo "$base doesn't have $name as it is here"
        missing=$((missing + 1))
    fi
done
[ "$missing" -eq 0 ]
