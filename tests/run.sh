#!/bin/sh
# Compiles and tests the trading core with the Kotlin compiler bundled in Gradle (no Android SDK needed)
set -e
cd "$(dirname "$0")/.."
L=${GRADLE_HOME:-/opt/gradle}/lib
CP=$(ls $L/kotlin-compiler-embeddable-*.jar $L/kotlin-stdlib-*.jar $L/kotlin-script-runtime-*.jar $L/kotlin-reflect-*.jar $L/kotlin-daemon-embeddable-*.jar $L/trove4j-*.jar $L/annotations-*.jar $L/kotlinx-coroutines-core-jvm-*.jar | tr '\n' ':')
OUT=$(mktemp -d)
STD=$(ls $L/kotlin-stdlib-[0-9]*.jar)
java -cp "$CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -cp "$STD" -d "$OUT" app/src/main/java/com/meridian/core tests/CoreTest.kt
java -cp "$OUT:$STD" CoreTestKt
