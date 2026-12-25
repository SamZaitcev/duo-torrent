#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
jdk="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
jar=build/intermediates/runtime_app_classes_jar/debug/bundleDebugClassesToRuntimeJar/classes.jar
test -f "$jar" || { echo "Run assembleDebug testDebugUnitTest first"; exit 1; }
build="$(mktemp -d)"
trap 'rm -rf -- "$build"' EXIT
"${CXX:-c++}" -shared -fPIC -std=c++20 -Wall -Wextra -Werror -O2 \
    -I"$jdk/include" -I"$jdk/include/linux" src/main/cpp/{jni,swarm}.cpp -o "$build/libswarm.so"
"$jdk/bin/javac" -cp "$jar" -d "$build" tests/RangeCheck.java
"$jdk/bin/java" -ea -Djava.library.path="$build" -cp "$jar:$build" cc.duo.torrent.RangeCheck
