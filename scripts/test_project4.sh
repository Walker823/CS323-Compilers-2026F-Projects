#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
export ANTLR_JAR="${ANTLR_JAR:-libs/antlr-4.13.2-complete.jar}"
export JAVA="${JAVA:-java}"
JAVAC="${JAVAC:-javac}"
# The starter's public-test runner invokes java through PATH.
export PATH="$(dirname "$(command -v "$JAVA")"):$PATH"
make test ANTLR_JAR="$ANTLR_JAR" JAVA="$JAVA" JAVAC="$JAVAC"
python3 tests/project4/check.py
mkdir -p target/test-classes
"$JAVAC" -encoding UTF-8 --release 17 -cp "target/project4.jar:$ANTLR_JAR" \
    -d target/test-classes tests/project4/SemanticApiTest.java
"$JAVA" -ea -cp "target/test-classes:target/project4.jar:$ANTLR_JAR" SemanticApiTest
