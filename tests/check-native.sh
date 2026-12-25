#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
build="$(mktemp -d)"
trap 'rm -f "$build/picker"; rmdir "$build"' EXIT
"${CXX:-c++}" -std=c++20 -Wall -Wextra -Werror -O2 -Isrc/main/cpp \
    tests/picker_test.cpp src/main/cpp/swarm.cpp -o "$build/picker"
"$build/picker"
