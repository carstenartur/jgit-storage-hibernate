# JGit in JavaScript with TeaVM

This experimental module is opt-in. The normal reactor, Hibernate database
schema and published BOM are unchanged. JGit 8.0.0.202612020050-r and TeaVM
0.17.1 are pinned because the compiler adapter depends on specific internals.

## Local verification

From the repository root, use JDK 25, Maven 3.9, Node.js 24 and Git.

```sh
mvn -Dteavm -pl jgit-teavm clean verify
```

For the additional browser suite, install Playwright once in this module.
A preinstalled browser can be selected with CHROME instead of downloading one.

```sh
cd jgit-teavm
npm ci --ignore-scripts
npx playwright install chromium
cd ..
mvn -Dteavm -pl jgit-teavm clean verify -Druntime=browser
```

The standalone equivalent is `mvn -f jgit-teavm/pom.xml clean verify -Druntime=browser`.
Use `-o` with a populated Maven cache. Tests need no remote Git service.
Run the test phase as part of verify. It produces the JVM reference snapshot.

## Block-backed repository in OPFS

Serve these three build outputs together in one directory on HTTPS or localhost.
The worker imports GitText.js, so the main page only needs dfs.mjs.

- `target/js/GitText.js`
- `target/classes/dfs-worker.js`
- `target/classes/dfs.mjs`

For a new repository, in an ES module:

```js
import {openRepository} from './dfs.mjs';
const repo = openRepository('design');
const file = 'architecture.taxdsl';
const base = await repo.commit('main', '', file, 'first draft', 'Start');
await repo.branch('draft/a', 'refs/heads/main');
await repo.tag('baseline', 'refs/heads/main');
const next = await repo.commit('draft/a', base.value, file, 'revision', 'Edit');
await repo.tag('review', 'refs/heads/draft/a', 'For review');
console.log((await repo.read('refs/tags/review', file)).value);
console.log((await repo.list()).value);
```

The example writes placeholder text. The storage layer has no DSL parser.
Results include value, bytes (logical data file length) and metrics (pack/index
I/O only). Commit returns the new ID. Pass the expected branch tip on every
edit, with an empty string only for a new root. A stale write fails. The list
contains full ref names and IDs separated by a space, one pair per line.
Tags with a message are annotated. An existing tag cannot be moved via this API.
Create branches from a full ref, including a tag. Use UTF-8 text files with
flat ASCII names starting with a letter, digit or underscore.

### Storage and failure model

OpfsRepository extends JGit DfsRepository. Its DfsObjDatabase streams JGit
PACK and INDEX bytes in chunks up to 64 KiB. A DfsRefDatabase stores direct
branch and tag refs. An OPFS directory per key contains an append-only
`objects` file and a JSON `manifest` with the published end, logical file
extents, pack metadata and refs. Reads seek to relevant ranges through
ReadableChannel. Creating a branch or lightweight tag updates metadata only.
No Base64 snapshot or history reconstruction is involved.

Each operation uses a new dedicated worker and an exclusive synchronous
access handle. Calls from one openRepository instance queue. A concurrent
writer from another instance or tab can fail to acquire the handle. Reopen
and check the tip before retrying. Data is flushed before manifest replacement.
The next open trims any tail beyond the published end. A truncated data file
is rejected. This is a local trusted cache, without a power-loss guarantee,
encryption, remote synchronization, multi-ref transactions or recovery from
corrupt metadata. Keep a separate authoritative copy. Origin storage can be
cleared. Isolate repositories by user and workspace and clear local data
according to the application's retention policy.

The module currently supports insertion packs only. There is no compaction,
reflog, symbolic HEAD, transport, deletion or merge API for this store.
The manifest grows with the number of packs and is read on each operation.
A read materializes its selected text file. Per-request worker startup and
the absence of a shared block cache favor explicit saves over per-keystroke
commits. The older snapshot API below uses separate storage and has no
automatic migration.

### Verification

The JVM suite reopens the same DFS implementation against temporary files,
including a missing-index test. The browser suite uses real OPFS, closes
Chromium, and launches it again on the same temporary profile. It checks
diverging branches, both tag forms, preservation of a second file, every
character of a 400,000-character document, stale updates, duplicate tags,
invalid names, repository isolation, and simulated unpublished trailing bytes.
The test logs byte counts without counting manifest I/O or the JS bundle.

## Legacy snapshot API

Serve target/js/GitText.js as a classic script and target/classes/storage.mjs
as a module from the same secure origin (localhost works). The generated
script also supports CommonJS. In a module after loading the classic script:

```js
import {repositoryStore} from './storage.mjs';
const store = repositoryStore('indexedDB', 'notes'); // or 'opfs'
const previous = await store.load() ?? '';
const next = self.append(previous, 'Hello Git', 'Edit', Math.floor(Date.now()/1000));
await store.save(next);
console.log(self.readRevision(next, 0)); // most recent
console.log(self.readRevision(next, 1)); // parent, or null
```

Each snapshot contains a linear history of document.txt on main. Each
revision stores the raw blob, tree and commit as Base64, plus its expected
commit ID. Restore reinserts objects into a fresh JGit InMemoryRepository,
checks the IDs, parent chain and file entry, updates the ref and reads via
RevWalk and TreeWalk. Use small trusted local snapshots only. The limit
is 8 MiB of encoded ASCII. Each update rebuilds the history. This format
does not persist arbitrary repositories, multiple refs, tags, or working
trees. The last writer wins across tabs. Keep backups outside browser storage.
The demo identity is fixed and timestamps use signed 32-bit epoch seconds.

The JavaScript diff returns JSON with zero-based half-open line intervals.
The text merge returns null for conflicts. The repository, rawId and delta
exports are test probes. Full pack interchange and remote transports are
outside this experiment.

## Portability boundary

The JVM uses the original JGit dependency. No JGit source checkout or
fork is required. BrowserCompiler generates a separate, temporary
target/browser-jgit.jar with ASM for TeaVM only. Never use that JAR on
the JVM or distribute it. Keep upstream license notices with distributed
outputs. The build does not publish artifacts.

- BrowserDigest uses JGit's own SHA1Java with its normal collision checks.
  Lazy initialization avoids recursion through SystemReader. DigestStream
  supports the checksum boundary used by the pack index writer.
- Logging uses SLF4J NOP. The browser has an empty non-writable config and a
  local hostname. The SystemReader config getters bypass JVM file and process
  detection. Enum enumeration uses getEnumConstants instead of reflective
  method lookup. No general ClassLoader, filesystem or process emulation.
- Locks and compare-and-set cells model synchronous execution in a single
  JavaScript realm. No worker sharing, asynchronous callbacks inside locks,
  background eviction or general executor support. The browser compiler
  suppresses RepositoryCache.configureEviction. Storage I/O runs separately.
- A fresh compression stream wraps the reset Deflater for each DFS object.
  The bounded read adapter stops when the requested block is full. Both
  address behavior observed with this TeaVM version.

## Evidence

Scenario.run is shared by the JVM and the JS export. It inserts a blob,
a tree, two commits with the same tree and two refs, checks the parent walk
and reads hello.txt. The native Git control independently writes the same
objects in a temporary bare repository. The snapshot test additionally
changes document content, checks Unicode, history and corrupt data, and
compares serialized bytes across runtimes. Browser tests use an intercepted
localhost page with real origin storage. Each backend is read after two
page reloads, including an intervening append. These tests do not establish
crash safety, concurrent editing, or portability to other browsers.
