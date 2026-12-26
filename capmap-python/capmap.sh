#!/bin/sh
# capmap as one word, so that it also works from a variable in zsh. setup.sh installs it.
exec python3 "$(dirname "$0")/capmap" "$@"
