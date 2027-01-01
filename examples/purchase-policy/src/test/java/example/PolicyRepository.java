/* SPDX-License-Identifier: BSD-3-Clause */
package example;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.github.carstenartur.jgit.storage.hibernate.DefaultHibernateRepositoryFactory;
import io.github.carstenartur.jgit.storage.hibernate.HibernateGitStorage;
import io.github.carstenartur.jgit.storage.hibernate.RepositoryName;
import io.github.carstenartur.jgit.storage.hibernate.config.HibernateSessionFactoryProvider;
import io.github.carstenartur.jgit.storage.hibernate.search.SearchEntities;
import io.github.carstenartur.jgit.storage.hibernate.search.profile.SearchIndexingProfile;
import io.github.carstenartur.jgit.storage.hibernate.search.service.CommitIndexer;
import io.github.carstenartur.jgit.storage.hibernate.search.service.GitHistorySearchService;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Properties;
import java.util.UUID;
import org.eclipse.jgit.lib.CommitBuilder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.ObjectChecker;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.TreeFormatter;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.hibernate.SessionFactory;

/** One H2 database and one heap index per use. Fixed identities and times keep Git IDs stable. */
final class PolicyRepository implements AutoCloseable {
  static final String REPO = "approval-workflows";
  static final String MAIN = "refs/heads/main";
  static final String FILENAME = "purchase-approval.yaml";
  static final String POLICY = "workflows/" + FILENAME;
  static final String NOTES = "notes/review.txt";

  private final HibernateSessionFactoryProvider provider;
  private final HibernateGitStorage storage;
  final SessionFactory sessions;
  final Repository git;
  final CommitIndexer indexer;
  final GitHistorySearchService history;
  private int sequence;

  PolicyRepository(SearchIndexingProfile profile) {
    Properties settings = new Properties();
    settings.setProperty("hibernate.connection.url", "jdbc:h2:mem:" + UUID.randomUUID());
    settings.setProperty("hibernate.connection.driver_class", "org.h2.Driver");
    settings.setProperty("hibernate.hbm2ddl.auto", "create-drop");
    settings.setProperty("hibernate.search.backend.type", "lucene");
    settings.setProperty("hibernate.search.backend.lucene_version", "9.12.3");
    settings.setProperty("hibernate.search.backend.directory.type", "local-heap");
    settings.setProperty("hibernate.search.indexing.plan.synchronization.strategy", "sync");
    settings.setProperty(SearchIndexingProfile.PROFILE_PROPERTY, profile.id());
    provider = new HibernateSessionFactoryProvider(settings, SearchEntities.annotatedClasses());
    sessions = provider.getSessionFactory();
    storage = new DefaultHibernateRepositoryFactory(sessions).open(new RepositoryName(REPO));
    git = storage.repository();
    indexer = new CommitIndexer(sessions, REPO);
    history = new GitHistorySearchService(sessions);
  }

  ObjectId initial() throws IOException {
    ObjectId initial = commit("Publish purchase approval workflow", 10000, "manager", null);
    assertEquals(RefUpdate.Result.NEW, publish(ObjectId.zeroId(), initial));
    return initial;
  }

  ObjectId requireTwo(ObjectId initial) throws IOException {
    return commit("Require dual control for high-value purchases", 10000, "dualcontrol", null, initial);
  }

  ObjectId raiseLimit(ObjectId fourEyes) throws IOException {
    return commit("Raise the purchase limit", 12000, "dualcontrol", null, fourEyes);
  }

  RefUpdate.Result publish(ObjectId expected, ObjectId next) throws IOException {
    RefUpdate update = git.updateRef(MAIN);
    update.setExpectedOldObjectId(expected);
    update.setNewObjectId(next);
    return update.update();
  }

  ObjectId commit(String subject, int limit, String mode, String notes, ObjectId... parents)
      throws IOException {
    String yaml = "id: purchase-approval\napprovalLimit: " + limit + "\napprovalMode: " + mode + "\n";
    try (ObjectInserter out = git.newObjectInserter()) {
      TreeFormatter root = new TreeFormatter();
      // Tree entries are single names, in Git order. Each directory has its own tree.
      if (notes != null) {
        root.append("notes", FileMode.TREE, directory(out, "review.txt", notes));
      }
      root.append("workflows", FileMode.TREE, directory(out, FILENAME, yaml));

      var actor = new PersonIdent("Approval Service", "approval@example.invalid",
          Instant.parse("2026-03-10T10:00:00Z").plusSeconds(sequence++), ZoneOffset.UTC);
      CommitBuilder commit = new CommitBuilder();
      commit.setTreeId(checkedTree(out, root));
      commit.setParentIds(parents);
      commit.setAuthor(actor);
      commit.setCommitter(actor);
      commit.setMessage(subject);
      ObjectId id = out.insert(commit);
      out.flush();
      return id;
    }
  }

  private static ObjectId directory(ObjectInserter out, String name, String content)
      throws IOException {
    TreeFormatter tree = new TreeFormatter();
    tree.append(name, FileMode.REGULAR_FILE, out.insert(Constants.OBJ_BLOB, content.getBytes(UTF_8)));
    return checkedTree(out, tree);
  }

  private static ObjectId checkedTree(ObjectInserter out, TreeFormatter tree) throws IOException {
    byte[] bytes = tree.toByteArray();
    new ObjectChecker().checkTree(bytes);
    return out.insert(Constants.OBJ_TREE, bytes);
  }

  String read(ObjectId id, String path) throws IOException {
    try (RevWalk walk = new RevWalk(git);
        TreeWalk file = TreeWalk.forPath(git, path, walk.parseCommit(id).getTree())) {
      assertNotNull(file, path);
      return new String(git.open(file.getObjectId(0), Constants.OBJ_BLOB).getBytes(), UTF_8);
    }
  }

  @Override
  public void close() {
    try {
      storage.close();
    } finally {
      provider.close();
    }
  }
}
