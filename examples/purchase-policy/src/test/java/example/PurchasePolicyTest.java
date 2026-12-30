/* SPDX-License-Identifier: BSD-3-Clause */
package example;

import static example.PolicyRepository.FILENAME;
import static example.PolicyRepository.MAIN;
import static example.PolicyRepository.NOTES;
import static example.PolicyRepository.POLICY;
import static example.PolicyRepository.REPO;
import static io.github.carstenartur.jgit.storage.hibernate.search.profile.SearchIndexingProfile.CONTENT;
import static io.github.carstenartur.jgit.storage.hibernate.search.profile.SearchIndexingProfile.DIFF_HUNKS;
import static org.eclipse.jgit.lib.RefUpdate.Result.FAST_FORWARD;
import static org.eclipse.jgit.lib.RefUpdate.Result.LOCK_FAILURE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.carstenartur.jgit.storage.hibernate.search.entity.GitCommitIndex;
import io.github.carstenartur.jgit.storage.hibernate.search.profile.SearchIndexingProfile;
import io.github.carstenartur.jgit.storage.hibernate.search.service.CommitHistoryQuery;
import java.util.Arrays;
import java.util.List;
import org.eclipse.jgit.lib.ObjectId;
import org.hibernate.SessionFactory;
import org.hibernate.search.mapper.orm.Search;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class PurchasePolicyTest {

  @ParameterizedTest
  @EnumSource(SearchIndexingProfile.class)
  void sameThreeCommitsInEachProfile(SearchIndexingProfile profile) throws Exception {
    try (var db = new PolicyRepository(profile)) {
      var initial = db.initial();
      var fourEyes = db.requireTwo(initial);
      var raised = db.raiseLimit(fourEyes);
      assertEquals(FAST_FORWARD, db.publish(initial, fourEyes));
      assertEquals(FAST_FORWARD, db.publish(fourEyes, raised));
      for (var id : List.of(initial, fourEyes, raised)) {
        db.indexer.indexCommit(db.git, id);
      }

      var text = db.history.searchCommitText(REPO, "dualcontrol", 10);
      var path = db.history.findByPath(REPO, FILENAME, 10);
      ObjectId[] expectedText = switch (profile) {
        case METADATA, PATHS -> new ObjectId[0];
        case CONTENT -> new ObjectId[] {fourEyes, raised};
        case DIFF_HUNKS -> new ObjectId[] {fourEyes};
      };
      assertIds(text, expectedText);
      assertIds(inChangedText(db.sessions, "dualcontrol"), expectedText);
      if (profile == SearchIndexingProfile.METADATA) {
        assertIds(path);
      } else {
        assertIds(path, initial, fourEyes, raised);
      }
      System.out.printf("%s  text=%d  path=%d%n", profile.id(), text.size(), path.size());
    }
  }

  // This narrower query deliberately excludes messages and path terms.
  private static List<GitCommitIndex> inChangedText(SessionFactory sessions, String term) {
    try (var session = sessions.openSession()) {
      return Search.session(session).search(GitCommitIndex.class)
          .where(f -> f.bool()
              .filter(f.match().field("repositoryName").matching(REPO))
              .must(f.match().field("changedText").matching(term)))
          .fetchHits(10);
    }
  }

  @Test
  void branchCanLeadTheIndex() throws Exception {
    try (var db = new PolicyRepository(CONTENT)) {
      var initial = db.initial();
      var fourEyes = db.requireTwo(initial);
      assertEquals(FAST_FORWARD, db.publish(initial, fourEyes));
      db.indexer.indexCommit(db.git, initial);
      assertEquals(fourEyes, db.git.resolve(MAIN));
      assertIds(db.history.searchCommitText(REPO, "dualcontrol", 10));
      assertIds(db.history.findByPath(REPO, FILENAME, 10), initial);

      db.indexer.indexCommit(db.git, fourEyes);
      assertIds(db.history.searchCommitText(REPO, "dualcontrol", 10), fourEyes);
      assertIds(db.history.findByPath(REPO, FILENAME, 10), initial, fourEyes);
      try (var session = db.sessions.openSession()) {
        Object[] row = session.createNativeQuery("""
            select short_message, index_profile, changed_paths, changed_text
            from git_commit_index
            where repository_name = :repo and object_id = :oid
            """, Object[].class)
            .setParameter("repo", REPO).setParameter("oid", fourEyes.name()).getSingleResult();
        assertEquals("Require dual control for high-value purchases", row[0]);
        assertEquals("content-v1", row[1]);
        assertEquals(POLICY, row[2]);
        assertEquals("\n--- " + POLICY + " ---\n" + db.read(fourEyes, POLICY), row[3]);
      }

      var raised = db.raiseLimit(fourEyes);
      assertEquals(FAST_FORWARD, db.publish(fourEyes, raised));
      db.indexer.indexCommit(db.git, raised);
      assertIds(db.history.searchCommitText(REPO, "dualcontrol", 10), fourEyes, raised);
      assertIds(db.history.findByPath(REPO, FILENAME, 10), initial, fourEyes, raised);
    }
  }

  @Test
  void exactPathAndWordCanMatchDifferentFiles() throws Exception {
    try (var db = new PolicyRepository(CONTENT)) {
      var initial = db.initial();
      var review = db.commit("Review policy", 10000, "dualcontrol", "orchardmarker\n", initial);
      assertEquals(FAST_FORWARD, db.publish(initial, review));
      db.indexer.indexCommit(db.git, initial);
      db.indexer.indexCommit(db.git, review);
      var query = CommitHistoryQuery.forRepository(REPO)
          .touchingExactPath(POLICY)
          .matchingText("orchardmarker")
          .limit(10).build();
      assertIds(db.history.findChanges(query), review);
      assertFalse(db.read(review, POLICY).contains("orchardmarker"));
      assertEquals("orchardmarker\n", db.read(review, NOTES));
    }
  }

  @Test
  void secondWriterHasAStaleExpectedId() throws Exception {
    try (var db = new PolicyRepository(CONTENT)) {
      var initial = db.initial();
      var fourEyes = db.requireTwo(initial);
      assertEquals(FAST_FORWARD, db.publish(initial, fourEyes));
      var first = db.raiseLimit(fourEyes);
      var second = db.commit("Other limit", 11000, "dualcontrol", null, fourEyes);
      assertEquals(FAST_FORWARD, db.publish(fourEyes, first));
      assertEquals(LOCK_FAILURE, db.publish(fourEyes, second));
      assertEquals(first, db.git.resolve(MAIN));
      assertTrue(db.read(db.git.resolve(MAIN), POLICY).contains("approvalLimit: 12000"));
    }
  }

  @Test
  void mergeRepeatsTheChangeRelativeToItsFirstParent() throws Exception {
    try (var db = new PolicyRepository(DIFF_HUNKS)) {
      var initial = db.initial();
      var side = db.requireTwo(initial);
      var main = db.commit("Record review", 10000, "manager", "Reviewed\n", initial);
      var merge = db.commit("Merge policy", 10000, "dualcontrol", "Reviewed\n", main, side);
      assertEquals(FAST_FORWARD, db.publish(initial, main));
      assertEquals(FAST_FORWARD, db.publish(main, merge));
      for (var id : List.of(initial, side, main, merge)) {
        db.indexer.indexCommit(db.git, id);
      }
      assertIds(db.history.searchCommitText(REPO, "dualcontrol", 10), side, merge);
      assertEquals(db.read(side, POLICY), db.read(merge, POLICY));
      assertEquals(db.read(main, NOTES), db.read(merge, NOTES));
    }
  }

  private static void assertIds(List<GitCommitIndex> hits, ObjectId... expected) {
    assertEquals(Arrays.stream(expected).map(ObjectId::name).sorted().toList(),
        hits.stream().map(GitCommitIndex::getObjectId).sorted().toList());
  }
}
