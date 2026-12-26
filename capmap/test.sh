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
# Dead code, and nothing but dead code, is reported as such
DEAD=$(sed -n '/^## Not in any flow/,/^## Unres/s/^- `\(.*\)` .*Started.java.*/\1/p' "$OUT/m/report.md" | sort | tr '\n' ' ')
if [ "$DEAD" != "Careful.deadBesideOverride Entry.deadEntry Keys.deadKey Loader.deadLoader NeverMade.deadBehindNeverMade OldKeys.deadOldKey " ]; then echo "FAIL: reported as run by nothing: $DEAD"; exit 1; fi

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
# The brd skill can be replaced, so the structure it shows is a contract: capmap must read it
sed -n '/^```json$/,/^```$/p' skills/brd/SKILL.md | sed '1d;$d' > "$OUT/reminders.json"
if ! $CAPMAP match "$OUT/reminders.json" --out "$OUT/a" 2>&1 | grep -q '^AC2  The organizer can turn reminders off'; then echo "FAIL: capmap cannot read the structure in the brd skill"; exit 1; fi
for D in check-story review-brd releaseinit extract-capability; do if ! grep -qF '`$HOME/.capmap/capmap.sh`' "skills/$D/SKILL.md"; then echo "FAIL: $D does not say how to run capmap"; exit 1; fi; done
echo "PASS: skills can be loaded"

# Whatever a BRD skill writes, it reaches check-story in one structure, or not at all. No index is needed
N="$OUT/new"; mkdir "$N"; sed '1s/^/  /' "$OUT/reminders.json" > "$N/same.json"; $CAPMAP story "$N/same.json" --out "$N/none" > "$N/same.txt"; cp "$N/same.json" "$N/once.json"; $CAPMAP story "$N/same.json" >> "$N/same.txt"
printf '\357\273\277{"source":"BRD 7","criteria":[{"text":"Buyers  get\\na mail","prio":1},"Refunds are TBD",{"text":"third","id":"AC 9"},{"id":7,"text":"Third"},{"id":"AC4","text":"last"}]}' > "$N/Loose File.json"; $CAPMAP story "$N/Loose File.json" > "$N/loose.txt"
printf '{"title":"loose-file","criteria":[{"id":"AC1","text":"Buyers get a mail"},{"id":"AC2","text":"Refunds are TBD"},{"id":"AC-9","text":"third"},{"id":"7","text":"Third"},{"id":"AC4","text":"last"}]}' > "$N/want.json"; $CAPMAP story "$N/want.json" > /dev/null
if grep -q "CHANGED\|LOOK AT" "$N/same.txt" || ! cmp -s "$N/same.json" "$N/once.json" || ! cmp -s "$N/Loose File.json" "$N/want.json"; then echo "FAIL: a story file is not brought into the one structure"; diff "$N/Loose File.json" "$N/want.json"; cat "$N/same.txt" "$N/loose.txt"; exit 1; fi
for X in 'field "source"' 'AC1: left out the field "prio"' 'no usable id, now AC2' 'id "AC 9" is now AC-9' 'AC2 has an open point' '7 says the same as AC-9' 'READY .*5 criteria'; do if ! grep -q "$X" "$N/loose.txt"; then echo "FAIL: capmap story does not say: $X"; exit 1; fi; done
bad() { printf '%s' "$1" > "$N/bad.json"; if $CAPMAP story "$N/bad.json" > "$N/bad.txt" || ! grep -q "PROBLEM  .*$2" "$N/bad.txt" || [ "$(cat "$N/bad.json")" != "$1" ]; then echo "FAIL: capmap story must refuse and not change: $1"; exit 1; fi; }
bad 'Buyers get a mail' 'not valid JSON'; bad '{"acs":["x"]}' 'no list called'; bad '{"criteria":[]}' 'is empty'; bad '{"criteria":[{"id":"A","text":"x"},{"id":"A","text":"y"}]}' 'two criteria are called A'; bad '{"criteria":[{"id":"A","text":" "}]}' 'A has no "text"'
for D in brd check-story; do if ! grep -q '`review-brd`' "skills/$D/SKILL.md"; then echo "FAIL: $D does not mention the review"; exit 1; fi; done
if ! grep -q 'capmap story' skills/check-story/SKILL.md; then echo "FAIL: check-story does not check the structure"; exit 1; fi
echo "PASS: every story file gets the same structure"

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
if ! report $STORY.check.json || ! grep -qF 'AC3: it does not say which words were searched for' "$OUT/report.txt"; then echo "FAIL: nothing was said about absence without a search"; cat "$OUT/report.txt"; exit 1; fi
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

# report: it never refuses. What does not hold is recorded with a remark, and does not count as proven
match $STORY.json
if ! report $STORY.check.json || ! diff -u src/test/stories/order-limit.report.md "$OUT/a/stories/order-limit.report.md"; then echo "FAIL: report changed"; cat "$OUT/report.txt"; exit 1; fi
remark() {  # name, expected remark, sed command that breaks the good check, expected line of the table
    sed "$3" $STORY.check.json > "$OUT/check.json"
    if cmp -s $STORY.check.json "$OUT/check.json"; then echo "FAIL: test case '$1' changes nothing"; exit 1; fi
    rm -f "$OUT/a/stories/order-limit.report.md"
    if ! report "$OUT/check.json" || ! grep -qF -- "$2" "$OUT/report.txt" || ! grep -qF -- "$2" "$OUT/a/stories/order-limit.report.md" || ! grep -qE -- "$4" "$OUT/report.txt"; then echo "FAIL: $1 was not recorded with \"$2\" and \"$4\""; cat "$OUT/report.txt"; exit 1; fi
}
remark "New from the assistant" "only a person can confirm" 's/"verdict": "No evidence found"/"verdict": "New"/' '^\| AC3 .*Confirmed by Test Reviewer, see remarks'
remark "New from the assistant, not reviewed" "only a person can confirm" 's/"verdict": "No evidence found"/"verdict": "New"/; s/"review": { "by": "Test Reviewer", "verdict": "New".*}/"review": null/' '^\| AC3 .*\*\*No evidence found\*\* \| Proposed, see remarks'
remark "an invented quote" "the quote is not inside" 's/notifier.send(/notifier.shout(/' '^\| AC2 .*\*\*Extend, not proven\*\* \| Proposed, see remarks'
remark "an invented quote, counted" "Extend without a quote" 's/notifier.send(/notifier.shout(/' '^4 criteria: 1 Exists, 1 New, 1 Can.t tell, 1 not proven'
remark "a reviewer's Exists without evidence" "confirmed without a quote" 's/"verdict": "New"/"verdict": "Exists"/' '^\| AC3 .*\*\*Exists\*\*, conflict \| Confirmed by Test Reviewer, see remarks'
remark "Extend without a gap" "does not say what is missing" '/"missing"/d' '^\| AC2 .*\*\*Extend\*\* \| Proposed, see remarks'
remark "Exists with a gap" "Extend may be the better verdict" 's/"verdict": "Extend"/"verdict": "Exists"/' '^\| AC2 .*\*\*Exists\*\* \| Proposed, see remarks'
remark "a review by nobody" "it needs a name and a verdict" 's/"by": "Test Reviewer", "verdict": "New"/"by": "", "verdict": "New"/' '^\| AC3 .*\*\*No evidence found\*\* \| Proposed, see remarks'
remark "a skipped criterion" "AC1 was judged twice" 's/"id": "AC4"/"id": "AC1"/' '^\| AC4 .*\*\*Not judged\*\* \| Open'
remark "a criterion of another story" "AC9 was judged, but is not in the story" 's/"id": "AC4"/"id": "AC9"/' '^\| AC4 .*\*\*Not judged'
remark "a reworded criterion" "wording of this criterion changed" 's/4ac39c3d/00000000/' "^\| AC1 .*\*\*Can't tell\*\* \| Story changed, check again"
remark "an unknown key" '"sure" is not a known key' 's/"id": "AC2"/"sure": 1, "id": "AC2"/' '^\| AC2 .*\*\*Extend\*\* \| Proposed, see remarks'
remark "an unknown verdict" 'the verdict "Maybe" is not one' 's/"verdict": "Extend"/"verdict": "Maybe"/' "^\| AC2 .*\*\*Can't tell"
remark "a quote that is too short" "evidence[0]: the quote is too short" 's/"notifier.send(.*;"/"id"/' '^\| AC2 .*not proven'
remark "a quote that is too short, by name" "evidence[0]: the quote is too short" 's/"notifier.send(.*;"/"id"/' '^  - AC2: evidence'
remark "an unknown flow" "flow 0000000000 is not in the index" 's/a86f818251/0000000000/' '^\| AC2 .*\*\*Extend\*\*'
sed "s/\"verdict\": \"Can't tell\"/\"verdict\": \"No evidence found\"/" $STORY.check.json > "$OUT/check.json"; report "$OUT/check.json"; if ! grep -q '^Nearest code, which does not do this' "$OUT/a/stories/order-limit.report.md"; then echo "FAIL: evidence of absence is not shown as the nearest code"; exit 1; fi
# any model: other spellings, a code fence and the name of the model change nothing else
{ echo '```json'; sed "s/\"verdict\": \"Can't tell\"/\"verdict\": \"CANNOT_TELL\"/; s/\"verdict\": \"No evidence found\"/\"verdict\": \"not found\"/; s/\"verdict\": \"Exists\",\$/\"verdict\": \"exists\",/; s/\"story\": \"order-limit\"/\"judged_by\": \"some-model-1\", \"story\": \"order-limit\"/" $STORY.check.json; echo '```'; } > "$OUT/check.json"
report "$OUT/check.json" || true; grep -v 'some-model-1' "$OUT/a/stories/order-limit.report.md" | cat -s | diff - src/test/stories/order-limit.report.md > "$OUT/diff.txt" || true
if [ -s "$OUT/diff.txt" ] || ! grep -q '^Proposed by some-model-1\.$' "$OUT/report.txt"; then echo "FAIL: another model's way of writing changed the report"; cat "$OUT/report.txt" "$OUT/diff.txt"; exit 1; fi
sed '$d' $STORY.check.json > "$OUT/check.json"; if report "$OUT/check.json" || ! grep -q 'ends too early' "$OUT/report.txt"; then echo "FAIL: a check file cut short"; exit 1; fi
# After the code changes the old verdict no longer counts, even though a person confirmed it. An old match is only a remark
rm -r "$OUT/changed"; cp -r src/test/sample "$OUT/changed"; sed 's/overLimit(order.getAmount())/overLimit(1)/' "$SERVICE" > "$SHOP/OrderService.java"; again
if ! report $STORY.check.json || ! grep -q 'indexed again after this story was matched' "$OUT/report.txt" || ! grep -q "^| AC1 .*Can't tell.*STALE" "$OUT/report.txt"; then echo "FAIL: an old match"; cat "$OUT/report.txt"; exit 1; fi
match $STORY.json
if ! report $STORY.check.json || ! grep -q "^| AC1 .*Can't tell.*STALE" "$OUT/report.txt" || ! grep -qF '1 of 4 verdicts confirmed' "$OUT/report.txt"; then echo "FAIL: a stale verdict still counts"; cat "$OUT/report.txt"; exit 1; fi
echo "PASS: report records everything and says what is not proven"

# report without match: quotes from any file of the repository, checked, hashed and masked in the same way
A="$OUT/any"; mkdir "$A"; cp -r src/test/sample "$A/repo"; RES="$A/repo/src/main/resources"; SAME=src/test/sample/src/main/resources; ARCHIVE=src/test/stories/order-archive
reindex() { $CAPMAP index "$A/repo" --out "$A/out" > /dev/null; }
judge() { $CAPMAP report "$A/order-archive.check.json" "$A/order-archive.json" --out "$A/out" > "$A/report.txt" 2>&1; }
reindex; cp $ARCHIVE.json $ARCHIVE.check.json "$A/"
if ! judge || ! diff -u $ARCHIVE.report.md "$A/out/stories/order-archive.report.md"; then echo "FAIL: quotes from any file: report changed"; cat "$A/report.txt"; exit 1; fi
if [ "$(grep -c '"hash"' "$A/order-archive.check.json") $(grep -c '"key"' "$A/order-archive.check.json")" != "5 4" ] || ! grep -q '"code": "shop.OrderRepository#markCancelled(Long)"' "$A/order-archive.check.json"; then echo "FAIL: hashes were not recorded"; cat "$A/order-archive.check.json"; exit 1; fi
cp "$A/order-archive.check.json" "$A/judged.json"; judge; if ! cmp -s "$A/judged.json" "$A/order-archive.check.json"; then echo "FAIL: a second report changed the check file"; exit 1; fi
if $CAPMAP report "$A/order-archive.check.json" --out "$A/out" > "$A/report.txt" 2>&1 || ! grep -q 'name the story file too' "$A/report.txt"; then echo "FAIL: report without a story or a match"; cat "$A/report.txt"; exit 1; fi
remark2() {  # name, expected remark, sed command that breaks the good check
    sed "$3" $ARCHIVE.check.json > "$A/order-archive.check.json"
    if cmp -s $ARCHIVE.check.json "$A/order-archive.check.json"; then echo "FAIL: test case '$1' changes nothing"; exit 1; fi; rm -f "$A/out/stories/order-archive.report.md"
    if ! judge || ! grep -qF -- "$2" "$A/report.txt" || ! grep -qF -- "$2" "$A/out/stories/order-archive.report.md"; then echo "FAIL: $1 was not recorded with \"$2\""; cat "$A/report.txt"; exit 1; fi
    if grep -q FAKE "$A/report.txt" "$A/out/stories/order-archive.report.md"; then echo "FAIL: $1 printed a secret"; exit 1; fi
}
file() { printf '%s\n' "s|\"file\": \"src/main/resources/application.yml\", \"quote\": \"after-days: 90\"|\"file\": \"$1\", \"quote\": \"$2\"|"; }
echo "after-days: 90" > "$OUT/outside.yml"; ln -s "$OUT/outside.yml" "$RES/link.yml"; printf 'after-days: 90\0' > "$RES/binary.dat"
# a full path, ./ and an index made with other rules
sed "s|\"src/main/resources/db|\"$A/repo/src/main/resources/db|; s|\"src/main/java|\"./src/main/java|" $ARCHIVE.check.json > "$A/order-archive.check.json"; if ! judge || grep -q remark "$A/report.txt" || ! diff $ARCHIVE.report.md "$A/out/stories/order-archive.report.md"; then echo "FAIL: another way to write a path"; cat "$A/report.txt"; exit 1; fi
echo "a.b=c" > "$A/r.properties"; cp $ARCHIVE.check.json "$A/"; if ! $CAPMAP report "$A/order-archive.check.json" "$A/order-archive.json" --rules "$A/r.properties" --out "$A/out" > "$A/report.txt" || ! grep -q 'not checked: the index was made with other rules' "$A/report.txt"; then echo "FAIL: other rules"; cat "$A/report.txt"; exit 1; fi
remark2 "an invented quote from a file" "the quote is not in src/main/resources/application.yml" 's/after-days: 90/after-days: 30/'
remark2 "a file that does not exist" "there is no file" "$(file src/main/resources/none.yml 'after-days: 90')"
remark2 "a path out of the repository" "must be a path from the root" "$(file ../../outside.yml 'after-days: 90')"
remark2 "an absolute path" "must be a path from the root" "$(file "$OUT/outside.yml" 'after-days: 90')"
remark2 "a link out of the repository" "leads out of the repository" "$(file src/main/resources/link.yml 'after-days: 90')"
remark2 "a binary file" "is not a text file" "$(file src/main/resources/binary.dat 'after-days: 90')"
remark2 "documentation" "is documentation" "$(file NOTES.md 'can be paid with a gift card')"
remark2 "test code" "is test code" "$(file src/test/java/shop/VoucherTest.java 'paid with a voucher')"
remark2 "a quote that occurs twice" "2 times (lines 4, 7)" 's/"line": 7, "quote": "enabled/"quote": "enabled/'
remark2 "a quote over two methods" "quote one method at a time" "$(file src/main/java/shop/OrderService.java 'return copy; } void cancel(Long id) {')"
for Q in 'password: \\"FAKE yaml secret\\"' '{MAIL_TOKEN:FAKE-default}' '- FAKE-listed' 'FAKE-block-2'; do remark2 "a secret in YAML" "contains a secret" "$(file src/main/resources/application.yml "$Q")"; done
remark2 "a secret in SQL" "contains a secret" "$(file src/main/resources/db/functions.sql "archiver PASSWORD 'FAKE-role'")"
for Q in 'db.password\\" value=\\"FAKE-attribute' '<password>FAKE-tag'; do remark2 "a secret in XML" "contains a secret" "$(file src/main/resources/settings.xml "$Q")"; done
remark2 "absence without a search" "does not say which words" '/"gift card", "voucher"/d'
remark2 "a search for nothing" "too short to search for" 's/"gift card", "voucher"/"-"/'
remark2 "a review of evidence without a hash" "added after the review" 's/"review": null/"review": { "by": "Test Reviewer", "verdict": "New" }/'
sed "$(file src/main/resources/application.yml 'token-timeout: 900')" $ARCHIVE.check.json > "$A/order-archive.check.json"; if ! judge || grep -q "remark" "$A/report.txt"; then echo "FAIL: a setting that only sounds secret"; cat "$A/report.txt"; exit 1; fi
rm "$RES/link.yml" "$RES/binary.dat"
echo '-- giftCards, GIFT_CARD; evoucher vouchery' > "$RES/words.sql"; cp $ARCHIVE.check.json "$A/"; judge
if ! grep -q '^- gift card: 1 file, `src/main/resources/words.sql`' "$A/out/stories/order-archive.report.md" || ! grep -q '^- voucher: in no file' "$A/out/stories/order-archive.report.md"; then echo "FAIL: the search of the reviewer's words"; grep '^- ' "$A/out/stories/order-archive.report.md"; exit 1; fi; rm "$RES/words.sql"
sed "$(file order-archive.json 'after 90 days')" $ARCHIVE.check.json > "$A/repo/order-archive.check.json"; cp $ARCHIVE.json "$A/repo/"
if ! $CAPMAP report "$A/repo/order-archive.check.json" "$A/repo/order-archive.json" --out "$A/out" > "$A/report.txt" || ! grep -q 'order-archive.json is not part of the code' "$A/report.txt"; then echo "FAIL: the story was accepted as its own proof"; cat "$A/report.txt"; exit 1; fi; rm "$A"/repo/order-archive*
# no evidence, but code quoted: shown as nearby code until a person has looked; not without a quote that holds
near() {  # name, quote, review, expected line count of the flag
    sed "/gift cards or vouchers/s/\$/ \"evidence\": [{ \"file\": \"src\/main\/resources\/application.yml\", \"quote\": \"$2\" }],/; /\"voucher\"/,/review/s/\"review\": null/\"review\": $3/" $ARCHIVE.check.json > "$A/order-archive.check.json"
    if ! judge || [ "$(grep -cE '^\| AC4 .*\*\*No evidence found\*\*, nearby code|nearby code quoted: AC4\.' "$A/out/stories/order-archive.report.md")" != "$4" ]; then echo "FAIL: nearby code: $1"; cat "$A/report.txt"; exit 1; fi
}
near "a quote that holds" "after-days: 90" null 2
near "an invented quote" "after-days: 30" null 0
near "a person looked" "after-days: 90" '{ "by": "Test Reviewer", "verdict": "New" }' 0
# two runs: the report says where they disagree, and the second never changes a verdict or stops the report
TWO=$ARCHIVE.second.check.json; cp $ARCHIVE.check.json $TWO "$A/"
if ! judge || ! diff -u $ARCHIVE.second.report.md "$A/out/stories/order-archive.report.md"; then echo "FAIL: two runs: report changed"; cat "$A/report.txt"; exit 1; fi
if ! cmp -s "$A/judged.json" "$A/order-archive.check.json" || [ "$(grep -c '"hash"' "$A/order-archive.second.check.json") $(grep -c '"key"' "$A/order-archive.second.check.json")" != "2 3" ]; then echo "FAIL: hashes of two runs"; exit 1; fi
if ! $CAPMAP report "$A/order-archive.second.check.json" "$A/order-archive.json" --out "$A/out" > "$A/report.txt" || ! diff $ARCHIVE.second.report.md "$A/out/stories/order-archive.report.md"; then echo "FAIL: report on the second file"; exit 1; fi
two() {  # name, expected text, sed for the first file, sed for the second
    sed "$3" $ARCHIVE.check.json > "$A/order-archive.check.json"; sed "$4" $TWO > "$A/order-archive.second.check.json"
    if ! judge || ! grep -qE -- "$2" "$A/report.txt"; then echo "FAIL: two runs: $1"; cat "$A/report.txt"; exit 1; fi
}
two "a review settles a disagreement" 'agree on 1 of 3 that can be compared\.\*\* \*\*Check first: AC3\.' '/The query behind/,/review/!{/A database function/,/review/s/"review": null/"review": { "by": "Test Reviewer", "verdict": "Exists" }/;}' ''
two "a review in the second file" 'AC1, second run: its review was left out: a review belongs in order-archive.check.json' '' '/updates the row/,/review/s/"review": null/"review": { "by": "Test Reviewer", "verdict": "Exists" }/'
if grep -q 'Confirmed by' "$A/report.txt"; then echo "FAIL: a review in the second file counts"; exit 1; fi
two "a file cut short" 'second run: it could not be read: not valid JSON' '' '$d'
two "a run for another story" 'second run: it is for the story "other"' '' 's/"story": "order-archive"/"story": "other"/'
two "the same verdict with proof" 'agree on 2 of 3 .*Check first: AC2\.' '' 's/the_archive/orders/'
cp $ARCHIVE.check.json "$A/order-archive.second.check.json"; judge; if ! grep -q 'second run: it is a copy of the first' "$A/report.txt" || grep -q 'runs agree' "$A/report.txt"; then echo "FAIL: a copy counts as a second run"; cat "$A/report.txt"; exit 1; fi
cp $ARCHIVE.check.json $TWO "$A/"; judge; echo '-- changed' >> "$RES/db/functions.sql"; cp $ARCHIVE.check.json "$A/"; judge
if ! grep -q '^| AC2 .*one run only' "$A/report.txt" || ! grep -q 'Second run:.* STALE' "$A/out/stories/order-archive.report.md"; then echo "FAIL: a second run on old code still counts"; cat "$A/report.txt"; exit 1; fi
cp "$SAME/db/functions.sql" "$RES/db/"; rm "$A/order-archive.second.check.json"
# demands: each is judged alone, capmap adds them up, and a limit is shown without lowering the verdict
DEM=$ARCHIVE.demands.check.json; cp $DEM "$A/order-archive.check.json"
if ! judge || ! diff -u $ARCHIVE.demands.report.md "$A/out/stories/order-archive.report.md"; then echo "FAIL: demands: report changed"; cat "$A/report.txt"; exit 1; fi
if [ "$(grep -c '"hash"' "$A/order-archive.check.json") $(grep -c '"key"' "$A/order-archive.check.json")" != "4 4" ]; then echo "FAIL: hashes of demands were not recorded"; exit 1; fi
cp "$A/order-archive.check.json" "$A/judged2.json"; judge; if ! cmp -s "$A/judged2.json" "$A/order-archive.check.json"; then echo "FAIL: a second report changed the demands"; exit 1; fi
dem() {  # name, expected text in the report, sed
    sed "$3" $DEM > "$A/order-archive.check.json"; if cmp -s $DEM "$A/order-archive.check.json"; then echo "FAIL: test case '$1' changes nothing"; exit 1; fi
    if ! judge || ! grep -qE -- "$2" "$A/out/stories/order-archive.report.md"; then echo "FAIL: demands: $1"; cat "$A/report.txt"; exit 1; fi
}
M90='/"after 90 days"/s/"met": "yes"/"met":'
dem "partly is Extend" '^\| AC2 .*\*\*Extend\*\* \| Proposed \|' "$M90 \"partly\"/"
dem "yes and no is Extend" '^\| AC2 .*\*\*Extend\*\* \| Proposed \|' "$M90 false/"
dem "partly and no is Extend: it is there, but does something else" '^\| AC2 .*\*\*Extend\*\* \| Proposed \|' "/cancelled orders/s/\"met\": \"yes\"/\"met\": \"partly\"/; $M90 \"no\"/"
dem "yes and can't see is Can't tell" "^\| AC2 .*\*\*Can't tell\*\*" "$M90 \"can't see\"/"
dem "no and can't see is Can't tell" "^\| AC3 .*\*\*Can't tell\*\*" "/\"orders are archived\"/s/\"met\": \"yes\"/\"met\": \"cannot see\"/"
dem "an unknown answer" 'demands\[1\]: met is not yes, partly, no or can.t see' "$M90 \"maybe\"/"
dem "an unknown answer counts as not seen" "^\| AC2 .*\*\*Can't tell\*\*" "$M90 \"maybe\"/"
dem "one demand without proof" '^\| AC2 .*\*\*Exists, not proven\*\*, with limits' 's/after-days: 90/after-days: 30/'
dem "one demand without proof, by name" '^- demands\[1\] is said to be met, without a quote' 's/after-days: 90/after-days: 30/'
dem "a short quote" '^- demands\[1\]\.evidence\[0\]: the quote is too short' 's/after-days: 90/90/'
dem "a verdict that does not follow" 'the verdict given is "Extend", but its own demands add up to Exists' 's/"reason": "The query/"verdict": "Extend", &/'
dem "the verdict of the demands counts" '^\| AC1 .*\*\*Exists\*\* \| Proposed, see remarks' 's/"reason": "The query/"verdict": "Extend", &/'
dem "a limit next to a demand" '^- Only on Sundays' "/after 90 days/s/\"met\"/\"limits\": [\"Only on Sundays\"], &/"
dem "searched words next to a demand" 'giftcard: in ' "/\"met\": \"no\"/s/\"met\"/\"searched\": [\"giftcard\"], &/"
dem "no demands" 'demands is not a list with something in it' 's/"demands": \[{ "demand": "an order can.*/"demands": [], "verdict": "not found",/'
dem "a limit that a person accepted" '^\| AC2 .*\*\*Exists\*\*, with limits \| Confirmed by Test Reviewer' '/archive.enabled/,/review/s/"review": null/"review": { "by": "Test Reviewer", "verdict": "Exists" }/'
if grep -q 'only with limits: is' "$A/report.txt"; then echo "FAIL: an accepted limit is still asked about"; exit 1; fi
cp $ARCHIVE.check.json "$A/"; sed 's/"reason": "/&Again: /' $DEM > "$A/order-archive.second.check.json"; judge; if ! grep -q 'both runs agree on 4 of 4' "$A/report.txt"; then echo "FAIL: a limit counts as a disagreement"; cat "$A/report.txt"; exit 1; fi
sed 's/after-days: 90/after-days: 30/' $DEM > "$A/order-archive.check.json"; judge; if ! grep -q 'both runs agree on 3 of 4' "$A/report.txt"; then echo "FAIL: a demand without proof agrees with one that has it"; cat "$A/report.txt"; exit 1; fi; rm "$A/order-archive.second.check.json"
sed 's/after-days: 90/after-days: 30/' "$SAME/application.yml" > "$RES/application.yml"; cp "$A/judged2.json" "$A/order-archive.check.json"; judge; if ! grep -q '^| AC2 .*STALE' "$A/report.txt"; then echo "FAIL: a demand does not become STALE"; exit 1; fi; cp "$SAME/application.yml" "$RES/application.yml"
# STALE: the setting, the rest of an SQL file and the method count; other settings and spacing do not
status() {  # name, criteria that must be STALE
    cp "$A/judged.json" "$A/order-archive.check.json"; judge || true; GOT=$(sed -n 's/^| \(AC[0-9]\) .*STALE.*/\1/p' "$A/report.txt" | tr '\n' ' ')
    if ! grep -q '^Wrote' "$A/report.txt" || [ "$GOT" != "$2" ]; then echo "FAIL: $1: STALE is \"$GOT\", expected \"$2\""; cat "$A/report.txt"; exit 1; fi
}
status "nothing changed" ""
{ echo "first: 1"; sed 's/max-attempts: 3/max-attempts: 5/' "$SAME/application.yml"; } > "$RES/application.yml"; status "another setting" ""
sed 's/after-days: 90/after-days: 30/' "$SAME/application.yml" > "$RES/application.yml"; status "the quoted setting" "AC2 "
sed 's/ archive:/ export:/' "$SAME/application.yml" > "$RES/application.yml"; status "the key above it" "AC2 "
cp "$SAME/application.yml" "$RES/application.yml"; sed 's/^    DELETE/    PERFORM 1;    DELETE/' "$SAME/db/functions.sql" > "$RES/db/functions.sql"; status "the same SQL file" "AC2 AC3 "
rm "$RES/db/functions.sql"; cp "$A/judged.json" "$A/order-archive.check.json"; if ! judge || ! grep -q 'there is no file' "$A/report.txt"; then echo "FAIL: a quote from a deleted file"; exit 1; fi
cp "$SAME/db/functions.sql" "$RES/db/"; REPO=src/main/java/shop/OrderRepository.java; sed "s/where o.id = ?1/& and o.status <> 'SENT'/" src/test/sample/$REPO > "$A/repo/$REPO"; reindex; status "the quoted query" "AC1 "
cp src/test/sample/$REPO "$A/repo/$REPO"; reindex; status "undone change" ""
sed 's/after 90 days/after 60 days/' $ARCHIVE.json > "$A/order-archive.json"; if ! judge || ! grep -q "^| AC2 .*Can't tell.*Story changed" "$A/report.txt"; then echo "FAIL: a reworded criterion kept its verdict"; exit 1; fi; cp $ARCHIVE.json "$A/"
# a parameter called password in one file makes a secret of what another file passes to it
echo 'package shop; class Seed { static Object user(String name, String password) { return name; } }' > "$A/repo/src/main/java/shop/Seed.java"
echo 'package shop; class Boot { Object admin = Seed.user("me", "FAKE-seed"); }' > "$A/repo/src/main/java/shop/Boot.java"; reindex
remark2 "a secret that another file reveals" "contains a secret" "$(file src/main/java/shop/Boot.java 'Seed.user(\\"me\\", \\"FAKE-seed\\")')"
if grep -rqa FAKE "$A/out"; then echo "FAIL: secrets in the output"; exit 1; fi
echo "PASS: report checks quotes from any file"

# One command sets up a repository, and running it again changes nothing. HOME is replaced, so the real ~/.capmap is left alone
R="$OUT/my repo"; mkdir -p "$R/.claude/skills/other" "$OUT/home"; touch "$R/pom.xml" "$R/.claude/skills/other/SKILL.md"; printf 'target/' > "$R/.gitignore"
for I in 1 2; do if ! HOME="$OUT/home" sh setup.sh "$R" > "$OUT/setup.txt" 2>&1; then echo "FAIL: setup.sh"; cat "$OUT/setup.txt"; exit 1; fi; done
if [ "$(cat "$R/.gitignore")" != "$(printf 'target/\ncapmap-out/')" ] || [ ! -f "$R/.claude/skills/other/SKILL.md" ] || ! diff -r skills "$R/.claude/skills" | grep -qx "Only in $R/.claude/skills: other"; then echo "FAIL: setup.sh changed the repository in another way than it says"; exit 1; fi
echo "our own" > "$R/.claude/skills/brd/SKILL.md"; echo old > "$R/.claude/skills/check-story/SKILL.md"; HOME="$OUT/home" sh setup.sh "$R" > /dev/null
if [ "$(cat "$R/.claude/skills/brd/SKILL.md")" != "our own" ] || ! cmp -s skills/check-story/SKILL.md "$R/.claude/skills/check-story/SKILL.md"; then echo "FAIL: an update must keep a replaced brd skill and renew the others"; exit 1; fi
echo text > "$OUT/a bad story.json"   # an AI keeps the command in a variable, which zsh does not split into words
for X in sh bash zsh; do if command -v $X > /dev/null; then
    if ! (unset CAPMAP_JAR; HOME="$OUT/home" $X -c 'C="$HOME/.capmap/capmap.sh"; $C --help') | grep -q "capmap index "; then echo "FAIL: the command in the skills does not work from a variable in $X"; exit 1; fi
    if (unset CAPMAP_JAR; cd "$OUT"; HOME="$OUT/home" $X -c 'C="$HOME/.capmap/capmap.sh"; $C story "a bad story.json"') > "$OUT/setup.txt" 2>&1 || ! grep -q PROBLEM "$OUT/setup.txt"; then echo "FAIL: capmap.sh does not pass on names with spaces, or the exit code, in $X"; cat "$OUT/setup.txt"; exit 1; fi; fi; done
if HOME="$OUT/home" sh setup.sh "$OUT/lib" > "$OUT/setup.txt" 2>&1 || ! grep -q "no pom.xml" "$OUT/setup.txt" || [ -e "$OUT/lib/.claude" ]; then echo "FAIL: setup.sh accepts a folder without a Java project"; exit 1; fi
echo '`python3 ~/.capmap/python/capmap`' > "$R/.claude/skills/releaseinit/SKILL.md"   # another capmap version has skills with the same names
if HOME="$OUT/home" sh setup.sh "$R" > "$OUT/setup.txt" 2>&1 || ! grep -q "already has capmap for Python or React" "$OUT/setup.txt"; then echo "FAIL: setup.sh overwrites the skills of another capmap version"; exit 1; fi
echo "PASS: one command sets up a repository"
