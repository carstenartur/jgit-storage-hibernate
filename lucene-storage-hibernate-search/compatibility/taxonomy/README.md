# Taxonomy workspace compatibility check

The [test overlay](restart.patch) is pinned to [Taxonomy ac57641f](https://github.com/carstenartur/Taxonomy/commit/ac57641f031b2ef759d1a64562b5dbccd6ea6444). It adds one method to the consumer's existing `CommitIndexSearchRestartTest` and one test-scoped dependency on the local adapter snapshot. The consumer keeps its own Spring Boot, ORM, Hibernate Search 8.4.2.Final, Lucene 9.12.3 and JGit storage 0.12.2 configuration. No application defaults change.

[Run 52331884979](https://github.com/carstenartur/jgit-storage-hibernate/actions/runs/52331884979)
passed this test on JDK 25 with [the storage revision f7b31a97](https://github.com/carstenartur/jgit-storage-hibernate/commit/f7b31a97358d7a9e090f38da4a8bded2ddc73278).
The patch was applied only in a disposable checkout. Taxonomy's default
configuration and the Taxonomy repository are unchanged.

Use JDK 25, Python 3, Maven 3.9 or later and a fresh, disposable checkout of Taxonomy. Start from the root of jgit-storage-hibernate. Both builds must use the same local Maven repository.

```sh
set -eu
candidate=$(python3 .github/scripts/verify-release-consistency.py --project-version)
overlay="$PWD/lucene-storage-hibernate-search/compatibility/taxonomy/restart.patch"
mvn -B -ntp -pl lucene-storage-hibernate-search -am -DskipTests install

cd ../Taxonomy
test "$(git rev-parse HEAD)" = "ac57641f031b2ef759d1a64562b5dbccd6ea6444"
git apply --check "$overlay"
git apply "$overlay"
sh ./mvnw -B -ntp -pl taxonomy-workspace -am -Dtaxonomy.frontend.skip=true -Dlucene-storage-hibernate.candidate="$candidate" \
  -Dtest='CommitIndexSearchRestartTest#reusesDatabaseIndexAfterRestart' \
  -Dsurefire.failIfNoSpecifiedTests=false test
grep -F 'name="reusesDatabaseIndexAfterRestart"' \
  taxonomy-workspace/target/surefire-reports/TEST-com.taxonomy.versioning.service.CommitIndexSearchRestartTest.xml
```

The report check guards against an empty selection in the multi-module build. The overlay uses the fixture's temporary, file-backed HSQLDB for both history and directory tables. The ORM session factories close before the second startup. The test verifies persisted file metadata before opening the consumer, two searchable records before lifecycle initialization, workspace isolation after initialization and zero full rebuilds. HSQLDB itself writes database files, while the separate Lucene filesystem directory remains absent.

This exercises Taxonomy's commit history and its production startup lifecycle. It does not cover the separate catalogue/embedding indexes, complete Spring Boot startup, or production database migrations.
