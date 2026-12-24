#!/usr/bin/env bash
# Plan and numbers: scripts/quality/break-lines/plan.env
set -uo pipefail
cd "$(dirname "$0")/../../.."
source scripts/quality/break-lines/plan.env
here=scripts/quality/break-lines
out=$PWD/break-out; mkdir -p "$out"
start=$(date +%s)
if [[ $JAVA_MINUTES -gt 0 ]]; then
	./gradlew -I $here/classpath.gradle printTestClasspath --no-daemon --console=plain -x sourcesJar -q || exit 1
	cp=$(cat build/break-classpath.txt)
	if [[ -n ${TRY_SUITES:-} ]]; then
		mkdir -p build/break "$out/java" && javac -nowarn -cp "$cp" -d build/break $here/TrySuites.java || exit 1
		timeout 300 java -Xmx2500m --enable-native-access=ALL-UNNAMED -cp "build/break:$cp" TrySuites "$out/java" $TRY_SUITES > "$out/java/try-log.txt" 2>&1
		cat "$out/java/try.txt" | cut -c1-2000; tail -n 20 "$out/java/try-log.txt" | cut -c1-500; exit 0
	fi
	mkdir -p build/break && javac -nowarn -cp "$cp" -d build/break $here/Hits.java $here/BreakLines.java || exit 1
	java_run() { java -Xmx2500m -XX:TieredStopAtLevel=1 --enable-native-access=ALL-UNNAMED -cp "build/break:$cp" BreakLines "$@"; }
	java_run plan "$out/java" "$SEED" "$JAVA_PER_CLASS" "$JAVA_CLASSES" 2>&1 | tail -60 || exit 1
	share() { # mode deadline
		for w in 0 1 2 3; do
			(for _ in $(seq 400); do java_run "$1" "$out/java" $w 4 "$2" >> "$out/java/log-$1-$w.txt" 2>&1; [[ $? == 75 ]] || break; done) &
		done; wait
	}
	share work $(( $(date +%s) + JAVA_MINUTES * 60 ))
	share blunt $(( $(date +%s) + JAVA_BLUNT_MINUTES * 60 ))
	wc -l "$out"/java/*.tsv; tail -n 5 "$out"/java/log-*
	git status --short | head
fi
if [[ $NODE_MINUTES -gt 0 ]]; then
	(cd coordinator && node scripts/prepare-owned-job.mjs)
	node $here/break-lines.mjs plan "$out/node" "$SEED" "$NODE_PER_FILE" "$NODE_FILES" 2>&1 | tail -60 || exit 1
	for w in 0 1 2 3; do rm -rf ../copy-$w; mkdir ../copy-$w; tar -c --exclude=./break-out --exclude=./build --exclude=./.gradle . | tar -x -C ../copy-$w; done
	node_share() {
		for w in 0 1 2 3; do node $here/break-lines.mjs "$1" "$out/node" $w 4 "$2" "../copy-$w" >> "$out/node/log-$1-$w.txt" 2>&1 & done; wait
	}
	node_share work $(( $(date +%s) + NODE_MINUTES * 60 ))
	node_share blunt $(( $(date +%s) + NODE_BLUNT_MINUTES * 60 ))
	wc -l "$out"/node/*.jsonl; tail -n 5 "$out"/node/log-*
fi
echo "took $(( ($(date +%s) - start) / 60 )) minutes"
