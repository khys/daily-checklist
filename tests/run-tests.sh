#!/bin/bash
# PeriodLogic / SyncLogic のJVMテスト (Android SDK不要、JDKのみ)
set -e
cd "$(dirname "$0")/.."
TC="${ANDROID_TOOLCHAIN:-$HOME/workspace/android-toolchain}"
export JAVA_HOME="${JAVA_HOME:-$TC/jdk}"
PATH="$JAVA_HOME/bin:$PATH"
OUT=tests/build; rm -rf "$OUT"; mkdir -p "$OUT"
javac -encoding UTF-8 -d "$OUT" \
  app/src/main/java/jp/muse/dailychecklist/PeriodLogic.java \
  app/src/main/java/jp/muse/dailychecklist/SyncLogic.java \
  tests/PeriodLogicTest.java tests/SyncLogicTest.java
java -cp "$OUT" PeriodLogicTest
java -cp "$OUT" SyncLogicTest
