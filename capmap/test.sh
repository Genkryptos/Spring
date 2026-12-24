#!/bin/sh
# Indexes the sample shop and compares every flow, step and rule with the expected result,
# then checks that flow ids and links survive changes to the code.
set -e
cd "$(dirname "$0")"
CAPMAP=${CAPMAP:-"java -jar target/capmap.jar"}
OUT=$(mktemp -d)
$CAPMAP index src/test/sample --out "$OUT/a" > /dev/null
{ $CAPMAP flows --out "$OUT/a"; sed -n '/never starts/,/^## Not in/p' "$OUT/a/report.md"; grep -hE '"(trigger|method|via|text)":' "$OUT"/a/flows/*.json; } > "$OUT/actual.txt"
if [ "$1" = "--accept" ]; then cp "$OUT/actual.txt" src/test/expected.txt; echo "Expected result updated"; exit 0; fi
if diff -u src/test/expected.txt "$OUT/actual.txt"; then echo "PASS: all sample flows and rules match"; else echo "FAIL: sample flows or rules changed"; exit 1; fi

# Add an endpoint that sorts first, add a parameter to a handler and push code down the file
cp -r src/test/sample "$OUT/changed"
SHOP="$OUT/changed/src/main/java/shop"
echo 'package shop; import org.springframework.web.bind.annotation.*; @RestController class Added { @DeleteMapping("/aaa") void first() { } }' > "$SHOP/Added.java"
sed 's/void take(@RequestParam int count)/void take(@RequestParam int count, String note)/; s/^package shop;/package shop;\n\n\n/' src/test/sample/src/main/java/shop/Wiring.java > "$SHOP/Wiring.java"
$CAPMAP index "$OUT/changed" --out "$OUT/b" > /dev/null
$CAPMAP flows --out "$OUT/a" | awk '{print $1}' | sort > "$OUT/before"
$CAPMAP flows --out "$OUT/b" | awk '{print $1}' | sort > "$OUT/after"
LOST=$(comm -23 "$OUT/before" "$OUT/after" | wc -l | tr -d ' '); NEW=$(comm -13 "$OUT/before" "$OUT/after" | wc -l | tr -d ' ')
if [ "$LOST" = 0 ] && [ "$NEW" = 1 ]; then echo "PASS: flow ids are stable"; else echo "FAIL: $LOST flow ids lost, $NEW new (expected 0 and 1)"; exit 1; fi
