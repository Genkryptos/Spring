#!/bin/sh
# Sets up capmap for one Java repository, for Claude Code and GitHub Copilot. Run it inside that repository,
# or give the folder: setup.sh /path/to/repo. Run it again to update; your own brd skill is kept. It builds capmap, puts the jar in
# ~/.capmap, copies the skills to .claude/skills and adds capmap-out/ to .gitignore. Nothing else is changed.
set -e
fail() { echo "capmap setup: $1" >&2; exit 1; }
setup() {
    REPO=$(cd "${1:-.}" 2>/dev/null && pwd) || fail "there is no folder $1"
    if ! ls "$REPO"/pom.xml "$REPO"/build.gradle "$REPO"/build.gradle.kts "$REPO"/settings.gradle "$REPO"/settings.gradle.kts 2>/dev/null | grep -q .; then
        fail "$REPO has no pom.xml or build.gradle. Run this in the top folder of your Java repository."; fi

    if grep -qsE '\.capmap/(python|react)/' "$REPO/.claude/skills/releaseinit/SKILL.md"; then
        fail "$REPO already has capmap for Python or React. Its skills have the same names, so run this in the folder of your Java code instead."; fi

    V=$(javac -version 2>&1 | sed -n 's/^javac \([0-9]*\).*/\1/p')
    if [ -z "$V" ] || [ "$V" -lt 17 ]; then fail "JDK 17 or later is needed, found ${V:-none}."; fi
    command -v mvn > /dev/null || fail "Maven is needed (mvn)."

    # Next to its own source it uses that. Downloaded alone, it gets the source first.
    TMP=; SRC=$(cd "$(dirname "$0")" && pwd)
    if [ ! -f "$SRC/src/main/java/capmap/Main.java" ]; then
        command -v git > /dev/null || fail "git is needed."
        TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
        echo "Downloading capmap..."; git clone -q --depth 1 "${CAPMAP_REPO:-https://github.com/Genkryptos/Spring}" "$TMP/capmap" || fail "the download failed."
        SRC=$TMP/capmap/capmap
    fi

    echo "Building capmap..."
    mvn -q -f "$SRC/pom.xml" package < /dev/null || fail "the build failed, see above."
    mkdir -p "$HOME/.capmap" "$REPO/.claude/skills"
    cp "$SRC/target/capmap.jar" "$SRC/capmap.sh" "$HOME/.capmap/"; chmod +x "$HOME/.capmap/capmap.sh"
    for D in "$SRC"/skills/*/; do N=$(basename "$D")
        if [ "$N" = brd ] && [ -e "$REPO/.claude/skills/brd" ]; then continue; fi    # made to be replaced, so never overwritten
        rm -rf "$REPO/.claude/skills/$N"; cp -R "${D%/}" "$REPO/.claude/skills/$N"; done
    if ! grep -qsE '^/?capmap-out/?$' "$REPO/.gitignore"; then
        if [ -s "$REPO/.gitignore" ] && [ -n "$(tail -c 1 "$REPO/.gitignore")" ]; then echo >> "$REPO/.gitignore"; fi
        echo "capmap-out/" >> "$REPO/.gitignore"; fi

    (unset CAPMAP_JAR; "$HOME/.capmap/capmap.sh" > /dev/null) || fail "capmap does not start, see above."
    echo "capmap is ready in $REPO"
    echo "Next: open it in Claude Code and type /releaseinit, or ask Copilot to \"run releaseinit\"."
}
setup "$@"
