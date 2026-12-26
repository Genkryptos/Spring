#!/bin/sh
# Sets up capmap for one React repository, for Claude Code and GitHub Copilot. Run it inside that repository,
# or give the folder: setup.sh /path/to/repo. Run it again to update; your own brd skill is kept. It puts capmap in
# ~/.capmap/react, copies the skills to .claude/skills and adds capmap-out/ to .gitignore. Nothing else is changed.
set -e
fail() { echo "capmap setup: $1" >&2; exit 1; }
setup() {
    REPO=$(cd "${1:-.}" 2>/dev/null && pwd) || fail "there is no folder $1"
    [ -f "$REPO/package.json" ] || fail "$REPO has no package.json. Run this in the top folder of your React app."
    node -e 'process.exit(parseInt(process.versions.node) < 18 ? 1 : 0)' 2>/dev/null || fail "Node.js 18 or later is needed (node)."
    command -v npm > /dev/null || fail "npm is needed."
    if [ -f "$REPO/.claude/skills/releaseinit/SKILL.md" ] && ! grep -q '\.capmap/react/' "$REPO/.claude/skills/releaseinit/SKILL.md"; then
        fail "$REPO already has capmap for another language. Its skills have the same names, so run this in the folder of your React code instead, such as frontend/."; fi

    # Next to its own source it uses that. Downloaded alone, it gets the source first.
    TMP=; SRC=$(cd "$(dirname "$0")" && pwd)
    if [ ! -f "$SRC/capmap/capmap.mjs" ]; then
        command -v git > /dev/null || fail "git is needed."
        TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
        echo "Downloading capmap..."; git clone -q --depth 1 "${CAPMAP_REPO:-https://github.com/Genkryptos/Spring}" "$TMP/capmap" || fail "the download failed."
        SRC=$TMP/capmap/capmap-react
    fi

    HOME_DIR=$HOME/.capmap/react; mkdir -p "$HOME_DIR" "$REPO/.claude/skills"
    cp "$SRC"/capmap/*.mjs "$SRC/capmap/capmap.sh" "$SRC/capmap/rules.json" "$SRC/capmap/package.json" "$SRC/capmap/package-lock.json" "$HOME_DIR/"; chmod +x "$HOME_DIR/capmap.sh"
    echo "Getting the TypeScript parser..."; npm ci --silent --ignore-scripts --no-audit --no-fund --prefix "$HOME_DIR" < /dev/null || fail "npm could not get the typescript package, see above."
    for D in "$SRC"/skills/*/; do N=$(basename "$D")
        if [ "$N" = brd ] && [ -e "$REPO/.claude/skills/brd" ]; then continue; fi    # made to be replaced, so never overwritten
        rm -rf "$REPO/.claude/skills/$N"; cp -R "${D%/}" "$REPO/.claude/skills/$N"; done
    if ! grep -qsE '^/?capmap-out/?$' "$REPO/.gitignore"; then
        if [ -s "$REPO/.gitignore" ] && [ -n "$(tail -c 1 "$REPO/.gitignore")" ]; then echo >> "$REPO/.gitignore"; fi
        echo "capmap-out/" >> "$REPO/.gitignore"; fi

    "$HOME_DIR/capmap.sh" > /dev/null || fail "capmap does not start, see above."
    echo "capmap for React is ready in $REPO"
    echo "Next: open it in Claude Code and type /releaseinit, or ask Copilot to \"run releaseinit\"."
}
setup "$@"
