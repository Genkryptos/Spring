#!/bin/sh
# Sets up capmap for one Python repository, for Claude Code and GitHub Copilot. Run it inside that repository,
# or give the folder: setup.sh /path/to/repo. Run it again to update; your own brd skill is kept. It puts capmap in
# ~/.capmap/python, copies the skills to .claude/skills and adds capmap-out/ to .gitignore. Nothing else is changed.
set -e
fail() { echo "capmap setup: $1" >&2; exit 1; }
setup() {
    REPO=$(cd "${1:-.}" 2>/dev/null && pwd) || fail "there is no folder $1"
    if [ -z "$(find "$REPO" -name '*.py' -not -path '*/.*' -not -path '*/node_modules/*' -print 2>/dev/null | head -1)" ]; then fail "$REPO has no .py files. Run this in the top folder of your Python repository."; fi
    python3 -c 'import sys; sys.exit(sys.version_info < (3, 9))' 2>/dev/null || fail "Python 3.9 or later is needed (python3)."
    if [ -f "$REPO/.claude/skills/releaseinit/SKILL.md" ] && ! grep -q '\.capmap/python/' "$REPO/.claude/skills/releaseinit/SKILL.md"; then
        fail "$REPO already has capmap for another language. Its skills have the same names, so run this in the folder of your Python code instead, such as backend/."; fi

    # Next to its own source it uses that. Downloaded alone, it gets the source first.
    TMP=; SRC=$(cd "$(dirname "$0")" && pwd)
    if [ ! -f "$SRC/capmap/__main__.py" ]; then
        command -v git > /dev/null || fail "git is needed."
        TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
        echo "Downloading capmap..."; git clone -q --depth 1 "${CAPMAP_REPO:-https://github.com/Genkryptos/Spring}" "$TMP/capmap" || fail "the download failed."
        SRC=$TMP/capmap/capmap-python
    fi

    HOME_DIR=$HOME/.capmap/python; mkdir -p "$HOME_DIR" "$REPO/.claude/skills"
    rm -rf "$HOME_DIR/capmap"; mkdir "$HOME_DIR/capmap"; cp "$SRC"/capmap/*.py "$SRC/capmap/rules.json" "$HOME_DIR/capmap/"
    cp "$SRC/capmap.sh" "$HOME_DIR/"; chmod +x "$HOME_DIR/capmap.sh"
    for D in "$SRC"/skills/*/; do N=$(basename "$D")
        if [ "$N" = brd ] && [ -e "$REPO/.claude/skills/brd" ]; then continue; fi    # made to be replaced, so never overwritten
        rm -rf "$REPO/.claude/skills/$N"; cp -R "${D%/}" "$REPO/.claude/skills/$N"; done
    if ! grep -qsE '^/?capmap-out/?$' "$REPO/.gitignore"; then
        if [ -s "$REPO/.gitignore" ] && [ -n "$(tail -c 1 "$REPO/.gitignore")" ]; then echo >> "$REPO/.gitignore"; fi
        echo "capmap-out/" >> "$REPO/.gitignore"; fi

    "$HOME_DIR/capmap.sh" > /dev/null || fail "capmap does not start, see above."
    echo "capmap for Python is ready in $REPO"
    echo "Next: open it in Claude Code and type /releaseinit, or ask Copilot to \"run releaseinit\"."
}
setup "$@"
