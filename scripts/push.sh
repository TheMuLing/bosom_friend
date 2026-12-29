#!/usr/bin/env bash
# Push to GitHub through gh-proxy without storing the token in .git/config.
# Requires: gh auth login (token is read at runtime).
set -euo pipefail

BRANCH="${1:-main}"
REMOTE_PATH="https://gh-proxy.com/https://x-access-token:$(gh auth token)@github.com/TheMuLing/bosom_friend.git"

export GIT_TERMINAL_PROMPT=0
git -c credential.helper= push "$REMOTE_PATH" "HEAD:refs/heads/${BRANCH}"
