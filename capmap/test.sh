#!/bin/sh
# Indexes the sample shop and compares every flow and step with the expected result.
set -e
cd "$(dirname "$0")"
CAPMAP=${CAPMAP:-"java -jar target/capmap.jar"}
OUT=$(mktemp -d)
$CAPMAP index src/test/sample --out "$OUT" > /dev/null
{ $CAPMAP flows --out "$OUT"; grep -hE '"(trigger|method|via|text)":' "$OUT"/flows/*.json; } > "$OUT/actual.txt"
if [ "$1" = "--accept" ]; then cp "$OUT/actual.txt" src/test/expected.txt; echo "Expected result updated"; exit 0; fi
diff -u src/test/expected.txt "$OUT/actual.txt" && echo "PASS: all sample flows match"
