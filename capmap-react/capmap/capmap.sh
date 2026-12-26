#!/bin/sh
# capmap as one word, so that it also works from a variable in zsh. setup.sh installs it.
exec node "$(dirname "$0")/capmap.mjs" "$@"
