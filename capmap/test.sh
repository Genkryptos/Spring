#!/bin/sh
# Indexes the sample shop and compares every flow, step and rule with the expected result,
# then checks that flow ids and links survive changes to the code.
set -e
cd "$(dirname "$0")"
CAPMAP=${CAPMAP:-"java -jar target/capmap.jar"}
OUT=$(mktemp -d)
$CAPMAP index src/test/sample --out "$OUT/a" > /dev/null
{ $CAPMAP flows --out "$OUT/a"; sed -n '/never starts/,/^## Not in/p' "$OUT/a/report.md"; grep -hE '"(trigger|method|via|text)":' "$OUT"/a/flows/*.json; } > "$OUT/actual.txt"
# Shapes from large real projects whose libraries are missing: nothing may stop the index, and only real gaps may be reported
$CAPMAP index src/test/messy --out "$OUT/m" > "$OUT/m.txt"
{ grep -E '^WARNING: capmap failed' "$OUT/m.txt" || true; grep -hE '"(trigger|confidence|method|via|op|target)":|Messy.java:[0-9]+ |Many.java:[0-9]+"|^    "[0-9a-f]{10}"' "$OUT"/m/flows/*.json; } > "$OUT/messy.txt"
if [ "$1" = "--accept" ]; then cp "$OUT/actual.txt" src/test/expected.txt; cp "$OUT/messy.txt" src/test/messy.txt; echo "Expected results updated"; exit 0; fi
if diff -u src/test/expected.txt "$OUT/actual.txt"; then echo "PASS: all sample flows and rules match"; else echo "FAIL: sample flows or rules changed"; exit 1; fi
if diff -u src/test/messy.txt "$OUT/messy.txt"; then echo "PASS: code with missing libraries is indexed"; else echo "FAIL: flows or gaps changed in the messy sample"; exit 1; fi

# A flow that is too large is cut, and what was cut is a flow of its own that the large one points to
(cat src/main/resources/spring.properties; echo "flow.max.steps=2") > "$OUT/small.properties"
$CAPMAP index src/test/sample --rules "$OUT/small.properties" --out "$OUT/s" > /dev/null; BIG=$(grep -l '"trigger": "POST /api/orders"' "$OUT"/s/flows/*.json)
if ! grep -q "\"via\": \"entry\"" "$BIG" || ! grep -q "\"left_out\"" "$BIG" || [ "$(grep -c '"method"' "$BIG")" -gt 2 ]; then echo "FAIL: a large flow was not cut"; exit 1; fi
$CAPMAP flows --out "$OUT/s" | awk '$2 == "PART" {print $1, $3}' > "$OUT/parts.txt"; FOUND=0
while read -r ID NAME; do if grep -q "\"$ID\"" "$BIG" && ! grep -q "\"method\": \"$NAME\"" "$BIG"; then FOUND=1; fi; done < "$OUT/parts.txt"
if [ $FOUND = 0 ]; then echo "FAIL: code that was cut from a large flow is lost"; exit 1; fi
if ! $CAPMAP save src/test/capabilities --out "$OUT/s" > "$OUT/cut.txt"; then echo "FAIL: a quote from code that was cut from a flow is refused"; cat "$OUT/cut.txt"; exit 1; fi
echo "PASS: large flows are cut without losing code"

# With the library on the classpath a call is known by its full class name; it must stay an exit
mkdir "$OUT/lib"; javac -d "$OUT/lib" $(find src/test/library/lib -name '*.java'); (cd "$OUT/lib" && jar cf ../lib.jar .)
for CP in "" "--classpath $OUT/lib.jar"; do
    $CAPMAP index src/test/library/app $CP --out "$OUT/l" > /dev/null
    if ! $CAPMAP flows --out "$OUT/l" | grep -q 'GET /price .*HTTP CALL RestOperations.getForObject'; then echo "FAIL: an HTTP call is missing from the exits (${CP:-no classpath})"; exit 1; fi
done
echo "PASS: exits do not depend on the classpath"

# Claude Code and Copilot load a skill only if its name matches its folder; every skill and file it mentions must exist
for D in skills/*/; do N=$(basename "$D"); F="$D/SKILL.md"
    if [ "$(head -1 "$F")" != "---" ] || ! grep -qx "name: $N" "$F" || ! grep -q '^description: .' "$F" || [ "$(sed -n 's/^description: //p' "$F" | wc -c)" -gt 1024 ]; then echo "FAIL: $F cannot be loaded as a skill"; exit 1; fi
done
for X in extract-capability/SKILL.md check-story/SKILL.md releaseinit/capmap-libs.gradle; do N=$(basename "${X%/SKILL.md}"); if [ ! -f "skills/$X" ] || ! grep -q "$N" skills/releaseinit/SKILL.md; then echo "FAIL: releaseinit needs $X"; exit 1; fi; done
for C in $(grep -ohE '`capmap [a-z]+' skills/*/SKILL.md | awk '{print $2}' | sort -u); do if ! $CAPMAP | grep -q "capmap $C "; then echo "FAIL: a skill uses the unknown command capmap $C"; exit 1; fi; done
if ! $CAPMAP --help | grep -q "capmap index "; then echo "FAIL: --help does not show the usage"; exit 1; fi
echo "PASS: skills can be loaded"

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
if grep -rqa FAKE "$OUT/m"; then echo "FAIL: secrets of the messy sample in the output"; exit 1; fi
for K in sentence flag header mail place second overload owner only parent common; do if ! grep -rqa "KEEP-$K" "$OUT/m"; then echo "FAIL: KEEP-$K is only text about secrets, but it was masked"; exit 1; fi; done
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

# DELTA: only what changed since the baseline is reported, also in a fresh clone that has no older index
D="$OUT/delta"; mkdir "$D"; cp -r src/test/sample "$D/repo"; cp -r src/test/capabilities "$D/cap"; DS="$D/repo/src/main/java/shop"; SRC=src/test/sample/src/main/java/shop
delta() { rm -rf "$D/out"; $CAPMAP index "$D/repo" --out "$D/out" > /dev/null; $CAPMAP delta "$D/cap" --out "$D/out" > "$D/delta.txt"; }
says() { if ! grep -qE -- "$2" "$D/delta.txt"; then echo "FAIL: delta, $1: expected \"$2\""; cat "$D/delta.txt"; exit 1; fi; }
silent() { if grep -qE -- "$2" "$D/delta.txt"; then echo "FAIL: delta, $1: did not expect \"$2\""; cat "$D/delta.txt"; exit 1; fi; }
delta; says "no baseline" "^No baseline"
$CAPMAP baseline "$D/cap" --out "$D/out" > /dev/null; if grep -qE 'repo\.save|overLimit\(order' "$D/cap/capmap-baseline.tsv"; then echo "FAIL: the baseline holds source code"; exit 1; fi
sed 's/^package shop;/package shop;\n\n/' "$SRC/OrderService.java" > "$DS/OrderService.java"; delta; says "moved code" "^Nothing changed"
sed 's/overLimit(long \([a-z]*\)) {/overLimit(long \1) { int z = 1;/' "$SRC/Customer.java" > "$DS/Customer.java"; delta
says "code that is not quoted" "^CHECK"; says "code that is not quoted" "changed shop.Customer#overLimit"; silent "code that is not quoted" "^(REDO|NEW|GONE)"
cp "$SRC/Customer.java" "$DS/Customer.java"; sed 's/overLimit(order.getAmount())/overLimit(1)/' "$SRC/OrderService.java" > "$DS/OrderService.java"; delta
says "quoted code" "^REDO"; says "quoted code" "^  place-order"; says "quoted code" "changed shop.OrderService#place.*flow 15b39f2853"; silent "quoted code" "^(CHECK|NEW|GONE)"
if $CAPMAP baseline "$D/cap" --out "$D/out" > /dev/null 2>&1; then echo "FAIL: a baseline was accepted with a stale capability"; exit 1; fi
cp "$SRC/OrderService.java" "$DS/OrderService.java"; printf 'package shop;\nimport org.springframework.web.bind.annotation.*;\n@RestController class Refunds { @PostMapping("/refunds") String refund() { return "ok"; } }\n' > "$DS/Refunds.java"; delta
says "new endpoint" "1 new, 0 changed, 0 gone"; says "new endpoint" "POST /refunds"
$CAPMAP baseline "$D/cap" --out "$D/out" > /dev/null; rm "$DS/Refunds.java"; delta; says "removed endpoint" "0 new, 0 changed, 1 gone"
# A change that runs in very many flows is listed once
many() { { printf 'package shop;\nimport org.springframework.web.bind.annotation.*;\n@RestController class Lots { String all() { return "%s"; }\n' "$1"; for N in $(seq 25); do echo "@GetMapping(\"/lots/$N\") String l$N() { return all(); }"; done; echo "}"; } > "$DS/Lots.java"; }
many a; delta; $CAPMAP baseline "$D/cap" --out "$D/out" > /dev/null; many b; delta; says "shared code" "0 new, 25 changed \(25 of them only in shared code\)"; says "shared code" "changed shop.Lots#all\(\)  \(25 flows\)"; silent "shared code" "/lots/"
sed 's/return "%s"/&/; s/String all() { return "b"; }/boolean all() { return new Customer().overLimit(1); }/; s/String l/boolean l/' "$DS/Lots.java" > "$D/Lots.java"; mv "$D/Lots.java" "$DS/Lots.java"; delta; $CAPMAP baseline "$D/cap" --out "$D/out" > /dev/null
sed 's/overLimit(long \([a-z]*\)) {/overLimit(long \1) { int z = 1;/' "$SRC/Customer.java" > "$DS/Customer.java"; sed 's/overLimit(order.getAmount())/overLimit(1)/' "$SRC/OrderService.java" > "$DS/OrderService.java"; delta
says "quoted and shared code" "    changed shop.OrderService#place"; says "quoted and shared code" "Customer#overLimit.*flows; capabilities: place-order"; silent "quoted and shared code" "^    changed shop.Customer#overLimit"
cp "$SRC/Customer.java" "$SRC/OrderService.java" "$DS/"; rm "$DS/Lots.java"; delta
# an index of unchanged input does nothing; any change to the input, the rules or its own files makes it run
twice() { $CAPMAP index "$D/repo" --out "$D/out" "$@" > "$D/twice.txt"; }
twice; if ! grep -q '^Up to date' "$D/twice.txt"; then echo "FAIL: unchanged code was indexed again"; exit 1; fi
for WHAT in code rules files; do
    case $WHAT in code) echo "// x" >> "$DS/Order.java"; twice;; rules) (cat src/main/resources/spring.properties; echo "x.y=z") > "$D/r.properties"; twice --rules "$D/r.properties";; files) rm "$(ls "$D"/out/flows/*.json | head -1)"; twice --rules "$D/r.properties";; esac
    if grep -q '^Up to date' "$D/twice.txt"; then echo "FAIL: changed $WHAT did not cause a new index"; exit 1; fi
done
echo "PASS: only changes since the baseline are reported"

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

# match: each criterion finds the right flow
rm -r "$OUT/a"; $CAPMAP index src/test/sample --out "$OUT/a" > /dev/null; save "$GOOD" > /dev/null
STORY=src/test/stories/order-limit; mkdir "$OUT/a/stories"
match() { $CAPMAP match "$1" --out "$OUT/a" > "$OUT/match.txt" 2>&1; }
report() { $CAPMAP report "$1" --out "$OUT/a" > "$OUT/report.txt" 2>&1; }
first() { awk -v ac="$1" '$1 ~ /^AC[0-9.]+$/ { on = $1 == ac } on && $1 ~ /^[0-9]+$/ { print $2; exit }' "$OUT/match.txt"; }
match $STORY.json
if report $STORY.check.json || ! grep -qF 'AC3: "No evidence found" needs a search with code words' "$OUT/report.txt"; then echo "FAIL: absence was accepted without a real search"; cat "$OUT/report.txt"; exit 1; fi
cp $STORY.words.json "$OUT/a/stories/"; match $STORY.json
if [ "$(first AC1) $(first AC2)" != "15b39f2853 a86f818251" ] || ! grep -q 'not in any flow: gift, voucher' "$OUT/match.txt" || ! grep -q '= Place an order' "$OUT/match.txt"; then echo "FAIL: match found the wrong flows"; cat "$OUT/match.txt"; exit 1; fi
if grep -qa 'gift card' "$OUT/a/graph.db"; then echo "FAIL: the story was stored in the database"; exit 1; fi
invalid() {  # name, expected reason, story JSON
    echo "$3" > "$OUT/story.json"
    if match "$OUT/story.json" || ! grep -qF -- "$2" "$OUT/match.txt"; then echo "FAIL: a story with $1 was not refused with \"$2\""; cat "$OUT/match.txt"; exit 1; fi
}
invalid "no criteria" "must look like" '{"title": "Pay", "criteria": []}'
invalid "an empty text" "Criterion 2 needs an id" '{"criteria": [{"id": "AC1", "text": "Pay"}, {"id": "AC2", "text": " "}]}'
invalid "the same id twice" "Two acceptance criteria are called AC1" '{"criteria": [{"id": "AC1", "text": "Pay"}, {"id": "AC1", "text": "Refund"}]}'
invalid "plain text" "is not valid JSON" 'AC1: Pay by card'
$CAPMAP match src/test/messy-story.json --out "$OUT/m" > "$OUT/match.txt"
if ! grep -m1 -E '^ +[0-9]+ ' "$OUT/match.txt" | grep -q 'POST /small'; then echo "FAIL: scattered words beat the one method that does it"; cat "$OUT/match.txt"; exit 1; fi
echo "PASS: match finds flows for each criterion"

# report: a claim needs evidence, and only a person can say New
match $STORY.json
if ! report $STORY.check.json || ! diff -u src/test/stories/order-limit.report.md "$OUT/a/stories/order-limit.report.md"; then echo "FAIL: report changed"; cat "$OUT/report.txt"; exit 1; fi
refuse() {  # name, expected reason, sed command that breaks the good check
    sed "$3" $STORY.check.json > "$OUT/check.json"
    if cmp -s $STORY.check.json "$OUT/check.json"; then echo "FAIL: test case '$1' changes nothing"; exit 1; fi
    if report "$OUT/check.json" || ! grep -qF -- "$2" "$OUT/report.txt" || ! grep -q '^REJECTED' "$OUT/report.txt"; then echo "FAIL: $1 was not rejected with \"$2\""; cat "$OUT/report.txt"; exit 1; fi
}
refuse "New from the assistant" "only a person can say New" 's/"verdict": "No evidence found"/"verdict": "New"/'
refuse "an invented quote" "the quote is not inside" 's/taxRule.apply(copy);/taxRule.addTax(copy);/'
refuse "Exists without evidence" "AC3: Exists needs evidence" 's/"verdict": "No evidence found"/"verdict": "Exists"/'
refuse "a reviewer's Exists without evidence" "AC3: Exists needs evidence" 's/"verdict": "New"/"verdict": "Exists"/'
refuse "Extend without a gap" "Extend must say what is missing" '/"missing"/d'
refuse "Exists with a gap" "the verdict is Extend, not Exists" 's/"verdict": "Extend"/"verdict": "Exists"/'
refuse "absence with evidence" "there is evidence" "s/\"verdict\": \"Can't tell\"/\"verdict\": \"No evidence found\"/"
refuse "a review by nobody" "review.by is missing" 's/"by": "Test Reviewer", "verdict": "New"/"by": "", "verdict": "New"/'
refuse "a skipped criterion" "AC4 has no verdict" 's/"id": "AC4"/"id": "AC1"/'
refuse "a reworded criterion" "AC1: key does not match" 's/4ac39c3d/00000000/'
refuse "evidence outside the flow" "is not part of flow" 's/"flows": \["a86f818251"\]/"flows": ["13abccda76"]/'
# After the code changes: match again first, then the old verdict no longer counts, even though a person confirmed it
rm -r "$OUT/changed"; cp -r src/test/sample "$OUT/changed"; sed 's/overLimit(order.getAmount())/overLimit(1)/' "$SERVICE" > "$SHOP/OrderService.java"; again
if report $STORY.check.json || ! grep -q 'run capmap match again' "$OUT/report.txt"; then echo "FAIL: an old match was accepted"; cat "$OUT/report.txt"; exit 1; fi
match $STORY.json
if ! report $STORY.check.json || ! grep -q "^| AC1 .*Can't tell.*STALE" "$OUT/report.txt" || ! grep -qF '1 of 4 verdicts confirmed' "$OUT/report.txt"; then echo "FAIL: a stale verdict still counts"; cat "$OUT/report.txt"; exit 1; fi
echo "PASS: report checks verdicts"
