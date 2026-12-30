# Search a purchase policy across three Git commits

Run this standalone example from the directory containing this README with JDK 21 and Maven 3.9.x.

```sh
mvn test
```

The POM targets the published Core and Search 0.12.2 artifacts. It runs independently of the Java 25 reactor. Maven resolves JGit 7.8.1.202611041320-r, Hibernate ORM 7.4.14.Final, Hibernate Search 8.4.1.Final, Lucene 9.12.3, H2 2.5.252 and JUnit Jupiter 6.1.3. To inspect the versions locally, run `mvn dependency:tree`. No database server or Docker installation is needed.

[PolicyRepository](src/test/java/example/PolicyRepository.java) uses a fresh in-memory H2 database, synchronous indexing and a local heap Lucene directory for each test. It builds a separate tree for each directory and runs JGit's `ObjectChecker` on every tree before insertion. The [older test helper in v0.12.2](https://github.com/carstenartur/jgit-storage-hibernate/blob/v0.12.2/jgit-storage-hibernate-search/src/test/java/io/github/carstenartur/jgit/storage/hibernate/search/VersionedApprovalWorkflowUseCaseTest.java#L105-L127) put a slash in a single tree entry.

## What to expect

[PurchasePolicyTest](src/test/java/example/PurchasePolicyTest.java) runs eight cases. The parameterized test uses the same identities, timestamps and file contents in four databases. The first commit sets `approvalMode: manager`. The second changes the mode to `dualcontrol`. The third changes only the limit from 10000 to 12000. The tests compare the returned Git IDs as well as printing counts.

| Profile | Text query for `dualcontrol` | SQL filename query |
| --- | ---: | ---: |
| `metadata-v1` | 0 | 0 |
| `paths-v1` | 0 | 3 |
| `content-v1` | 2 | 3 |
| `diff-hunks-v1` | 1 | 3 |

The service searches messages, path components and collected text. The direct Hibernate Search query in `inChangedText` targets only the collected text. They agree here because the subject says “dual control” and no path contains `dualcontrol`.

The other four tests isolate the following cases.

- `branchCanLeadTheIndex` checks the Git ref and the result sets after each indexing call. Text and path counts progress from 0/1 to 1/2 to 2/3. It also reads the SQL row and compares the stored text with the Git blob and its path header.
- `exactPathAndWordCanMatchDifferentFiles` finds the policy path and `orchardmarker` in the same commit, then reads both blobs to locate the word in `notes/review.txt`.
- `secondWriterHasAStaleExpectedId` checks `LOCK_FAILURE` and verifies that the accepted 12000 limit survives the attempted update to 11000.
- `mergeRepeatsTheChangeRelativeToItsFirstParent` finds both the side-branch commit and the merge, even with `diff-hunks-v1`.

## Compare the Git commands

For a command-line comparison, run this POSIX shell example in a fresh directory. It creates a separate checkout with the same policy edits and subjects. Git assigns its own timestamps and IDs here.

```sh
git init -q -b main policy-history
cd policy-history
git config user.name "Approval Service"
git config user.email "approval@example.invalid"
mkdir workflows
file=workflows/purchase-approval.yaml
policy() {
  printf 'id: purchase-approval\napprovalLimit: %s\napprovalMode: %s\n' "$1" "$2" > "$file"
  git add "$file"
  git commit -q --no-gpg-sign -m "$3"
}
policy 10000 manager 'Publish purchase approval workflow'
policy 10000 dualcontrol 'Require dual control for high-value purchases'
policy 12000 dualcontrol 'Raise the purchase limit'

git grep -n -F dualcontrol main -- "$file"
git log --format=%s -S'approvalMode: dualcontrol' main -- "$file"
git log --format=%s -G'approvalMode' main -- "$file"
git log --format=%s -S'approvalMode' main -- "$file"
```

The snapshot contains the value on line 3. Searching for the change in the count of the full setting yields only the second commit. The regular expression matches the second and first commits. The count of the key alone changes only in the first commit.
