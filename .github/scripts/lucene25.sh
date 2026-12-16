#!/usr/bin/env bash
set -euo pipefail
mkdir -p target
root=$(mktemp -d "$PWD/target/lucene25.XXXXXX")
trap 'rm -rf -- "$root/fixture"' EXIT
lscpu > "$root/cpu.txt"
run() {
  local mode=$1 name=$2 backend=hibernate-search-backend-lucene args="-Xmx1g -XX:ActiveProcessorCount=4"
  shift 2
  if [[ $mode != stable ]]; then backend+=-next; fi
  if [[ $mode == vector ]]; then args+=" --add-modules=jdk.incubator.vector"; fi
  mkdir "$root/$name"
  mvn -B -ntp -pl jgit-storage-hibernate-search -am test \
    -Dtest=SearchRoutingPerformanceIT -Dsurefire.failIfNoSpecifiedTests=false \
    -Djacoco.skip=true "-DargLine=$args" -Dsearch.routing.run=true \
    -Dsearch.routing.probe=true -Dsearch.routing.layouts=uniform -Dsearch.routing.shards=baseline,8 \
    "-Dsearch.routing.output=$root/$name" "-Dsearch.routing.source=$(git rev-parse HEAD)" \
    "-Dhibernate-search.lucene-backend-artifact=$backend" "$@" > "$root/$name/build.log" 2>&1 || {
      tail -80 "$root/$name/build.log"; return 1;
    }
}
for pair in 1-stable 1-next 1-vector 2-vector 2-stable 2-next 3-next 3-vector 3-stable; do
  mode=${pair#*-}
  run "$mode" "$pair"
  cat "$root/$pair/environment.properties" "$root/$pair/shards.csv"
  test "$(wc -l < "$root/$pair/shards.csv")" -eq 3
  if [[ $mode == vector ]]; then
    grep -q '^vector.impl=.*Panama' "$root/$pair/environment.properties"
  else
    grep -q '^vector.impl=.*Default' "$root/$pair/environment.properties"
  fi
done
for stage in seed rebuild rollback; do
  mode=stable
  case $stage in
    rebuild) mv "$root/fixture/lucene" "$root/fixture/old"; mode=vector ;;
    rollback) mv "$root/fixture/lucene" "$root/fixture/new"; mv "$root/fixture/old" "$root/fixture/lucene" ;;
  esac
  run "$mode" "$stage" "-Dsearch.routing.fixture=$root/fixture" "-Dsearch.routing.migration=$stage"
  cp "$root/fixture/$stage.ok" "$root/"
done
