#!/bin/sh
set -eu
cd "$(dirname "$0")"
mkdir -p .work dist
build="$(mktemp -d .work/compile-XXXXXX)"
mkdir -p "$build/main" "$build/tests"
javac --release 17 -encoding UTF-8 -Xlint:all -Werror -d "$build/main" src/main/java/loom/*.java
jar --create --file "$build/TraceLoom.jar" --main-class loom.Main -C "$build/main" . -C src/main/resources web
javac --release 17 -encoding UTF-8 -Xlint:all -Werror -cp "$build/TraceLoom.jar" -d "$build/tests" src/test/java/loom/*.java
for t in src/test/java/loom/*Test.java; do
  java -Dfile.encoding=UTF-8 -Xmx512m -cp "$build/TraceLoom.jar:$build/tests" "loom.$(basename "$t" .java)"
done
cp "$build/TraceLoom.jar" dist/TraceLoom.jar
echo 'Ready: java -jar dist/TraceLoom.jar --open'
