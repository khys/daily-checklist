#!/bin/bash
# PeriodLogic / SyncLogic / ReportSender のJVMテスト
# (ReportSender は android.jar に対してコンパイルする)
set -e
cd "$(dirname "$0")/.."
TC="${ANDROID_TOOLCHAIN:-$HOME/workspace/android-toolchain}"
export JAVA_HOME="${JAVA_HOME:-$TC/jdk}"
PATH="$JAVA_HOME/bin:$PATH"
AJAR="$TC/sdk/platforms/android-36/android.jar"
OUT=tests/build; rm -rf "$OUT"; mkdir -p "$OUT"
javac -encoding UTF-8 -cp "$AJAR" -d "$OUT" \
  app/src/main/java/io/github/khys/dailychecklist/PeriodLogic.java \
  app/src/main/java/io/github/khys/dailychecklist/SyncLogic.java \
  app/src/main/java/io/github/khys/dailychecklist/ReportLog.java \
  app/src/main/java/io/github/khys/dailychecklist/ReportSender.java \
  tests/PeriodLogicTest.java tests/SyncLogicTest.java \
  tests/ReportSenderTest.java
java -cp "$OUT:$AJAR" PeriodLogicTest
java -cp "$OUT:$AJAR" SyncLogicTest
java -cp "$OUT:$AJAR" ReportSenderTest
