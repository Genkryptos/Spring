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

# No secret from the sample may reach any output, and masking must not move lines
if LEAKS=$(grep -rao 'FAKE[A-Za-z0-9-]*' "$OUT/a"); then echo "FAIL: secrets in the output:"; echo "$LEAKS" | sort -u; exit 1; fi
# ...not with an older rules file that has no secret settings, nor left behind in a database made without masking
RULES=src/main/resources/spring.properties
grep -v '^secret\.' $RULES > "$OUT/old.properties"; { cat "$OUT/old.properties"; grep '^secret\.' $RULES | sed 's/=.*/=/'; } > "$OUT/off.properties"
$CAPMAP index src/test/sample --out "$OUT/s" --rules "$OUT/off.properties" > /dev/null
if ! grep -qa FAKE "$OUT/s/graph.db"; then echo "FAIL: the masking test proves nothing"; exit 1; fi
$CAPMAP index src/test/sample --out "$OUT/s" --rules "$OUT/old.properties" > /dev/null
mkdir "$OUT/tiny"; echo 'class Tiny { void run() { } }' > "$OUT/tiny/Tiny.java"          # small, so freed database pages are not simply reused
$CAPMAP index src/test/sample --out "$OUT/t" --rules "$OUT/off.properties" > /dev/null; $CAPMAP index "$OUT/tiny" --out "$OUT/t" > /dev/null
if grep -rqa FAKE "$OUT/s" "$OUT/t"; then echo "FAIL: secrets left with an older rules file or database"; exit 1; fi
LINE=$(grep -n 'form.user().length()' src/test/sample/src/main/java/shop/Login.java | cut -d: -f1)
if grep -A5 'User name is too long' "$OUT"/a/flows/http-post-login-*.json | grep -q "\"line\": $LINE,"; then echo "PASS: secrets are masked"; else echo "FAIL: masking moved line numbers"; exit 1; fi

# save: good evidence loads, bad evidence is rejected with the reason
GOOD=src/test/capabilities/place-order.json
mkdir "$OUT/caps" "$OUT/bad"
save() { $CAPMAP save "$1" --out "$OUT/a"; }
if save src/test/capabilities > "$OUT/save.txt" && grep -q '^OK  *place-order' "$OUT/save.txt"; then :; else echo "FAIL: a correct capability was not accepted"; cat "$OUT/save.txt"; exit 1; fi
reject() {  # name, expected reason, sed command that breaks the good file
    sed "$3" "$GOOD" > "$OUT/bad/place-order.json"
    if cmp -s "$GOOD" "$OUT/bad/place-order.json"; then echo "FAIL: test case '$1' changes nothing"; exit 1; fi
    if save "$OUT/bad/place-order.json" > "$OUT/save.txt" 2>&1 || ! grep -qF -- "$2" "$OUT/save.txt" || ! grep -q '^REJECTED' "$OUT/save.txt"; then echo "FAIL: $1 was not rejected with \"$2\""; cat "$OUT/save.txt"; exit 1; fi
}
reject "an invented quote" "the quote is not inside" 's/repo.save(copy);/repo.saveAndFlush(copy);/'
reject "a quote from another method" "the quote is not inside" 's/"repo.save(copy);"/"repo.markCancelled(id)"/'
reject "an unknown method" "is not in the index" 's/OrderService#place(Order)/OrderService#submit(Order)/'
reject "code outside the listed flows" "is not part of" 's/"15b39f2853", //'
reject "an unknown flow" "is not in the index" 's/2bd9798622/0000000000/'
reject "a quote that proves nothing" "too short" 's/"repo.save(copy);"/"copy"/'
reject "a masked quote" "masked secret" 's/"repo.save(copy);"/"repo.save([MASKED]);"/'
reject "missing evidence" "has no evidence" 's/"evidence": \[.*repo.save.*\]/"evidence": []/'
reject "an unknown key" "unknown key" 's/"actor"/"verdict": "Exists", "actor"/'
reject "a file cut short" "ends too early" '$d'
# The rejected copies above must not have replaced the good one, and a deleted file must disappear
sed 's/"place-order"/"order"/' "$GOOD" > "$OUT/caps/order.json"
if save "$OUT/caps" > "$OUT/save.txt" && grep -q '^REMOVED  *place-order' "$OUT/save.txt" && save "$GOOD" > /dev/null; then echo "PASS: save checks evidence"; else echo "FAIL: folder and database differ"; cat "$OUT/save.txt"; exit 1; fi

# STALE: moving or reformatting code changes nothing; changing the method or a validation rule does; undoing it clears it
rm -r "$OUT/changed"; cp -r src/test/sample "$OUT/changed"
again() { $CAPMAP index "$OUT/changed" --out "$OUT/a" > "$OUT/index.txt"; }
expect() { if ! grep -qF -- "$2" "$OUT/index.txt"; then echo "FAIL: $1: expected \"$2\""; cat "$OUT/index.txt"; exit 1; fi; }
SERVICE=src/test/sample/src/main/java/shop/OrderService.java
sed 's/^package shop;/package shop;\n\n\n/; s/if (order/if   (order/' "$SERVICE" > "$SHOP/OrderService.java"; again
expect "moved code" "Capabilities: 2 loaded, 0 STALE"
sed 's/overLimit(order.getAmount())/overLimit(1)/' "$SERVICE" > "$SHOP/OrderService.java"; again
expect "changed method" "Capabilities: 2 loaded, 2 STALE"; expect "changed method" "place-order: rules[1].evidence[0]: shop.OrderService#place(Order) has changed"
if ! grep -q '^- place-order: rules\[1\]' "$OUT/a/report.md"; then echo "FAIL: report.md does not list the stale capability"; exit 1; fi
if ! save "$GOOD" > "$OUT/save.txt" || ! grep -q '^STALE  *place-order' "$OUT/save.txt"; then echo "FAIL: saving old evidence did not say STALE"; cat "$OUT/save.txt"; exit 1; fi
sed 's/Order place(Order order)/Order submit(Order order)/' "$SERVICE" > "$SHOP/OrderService.java"; again
expect "renamed method" "shop.OrderService#place(Order) is not in the index"
cp "$SERVICE" "$SHOP/OrderService.java"; sed 's/@Positive/@PositiveOrZero/' src/test/sample/src/main/java/shop/Order.java > "$SHOP/Order.java"; again
expect "changed validation" "place-order: rules[0].evidence[0]: shop.Order#amount has changed"
sed 's/ORDERS = BASE + "/ORDERS = BASE + "\/v2/' src/test/sample/src/main/java/shop/Routes.java > "$SHOP/Routes.java"; again
expect "moved endpoint" "place-order: flow 15b39f2853 no longer exists"
cp src/test/sample/src/main/java/shop/Order.java src/test/sample/src/main/java/shop/Routes.java "$SHOP"; again
expect "undone change" "Capabilities: 2 loaded, 0 STALE"
echo "PASS: changed code makes capabilities STALE"
