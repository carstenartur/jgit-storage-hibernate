/* SPDX-License-Identifier: BSD-3-Clause */
package example;

import io.github.carstenartur.jgit.storage.hibernate.javaanalysis.JavaAnalysisConfiguration;
import io.github.carstenartur.jgit.storage.hibernate.javaanalysis.JavaFileSearchDocument;
import io.github.carstenartur.jgit.storage.hibernate.javaanalysis.JavaFileSearchField;
import io.github.carstenartur.jgit.storage.hibernate.javaanalysis.JavaFileSearchIndex;
import io.github.carstenartur.jgit.storage.hibernate.javaanalysis.JavaFileSearchQuery;
import io.github.carstenartur.jgit.storage.hibernate.javaanalysis.JavaSourceSnapshot;
import io.github.carstenartur.jgit.storage.hibernate.javaanalysis.JavaSourceStructure;
import io.github.carstenartur.jgit.storage.hibernate.javaanalysis.JavaSourceStructureExtractor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;

final class FindClasses {
    static void printMatches(Repository repo, String term) throws IOException {
        var documents = new ArrayList<JavaFileSearchDocument>();
        var declarations = new HashMap<String, JavaSourceStructure.TypeDeclaration>();
        var parser = new JavaSourceStructureExtractor();
        var config = JavaAnalysisConfiguration.java21SyntaxOnly();
        var field = JavaFileSearchField.SIMPLE_CLASS_NAME;
        var head = repo.resolve(Constants.HEAD);
        if (head == null) {
            throw new IllegalArgumentException("The repository has no HEAD commit.");
        }

        try (var commits = new RevWalk(repo); var files = new TreeWalk(repo)) {
            var commit = commits.parseCommit(head);
            files.addTree(commit.getTree());
            files.setRecursive(true);
            while (files.next()) {
                var path = files.getPathString();
                int kind = files.getRawMode(0) & FileMode.TYPE_MASK;
                if (kind != FileMode.TYPE_FILE || !path.endsWith(".java")) {
                    continue;
                }
                var blob = files.getObjectId(0);
                var text = new String(repo.open(blob).getBytes(), StandardCharsets.UTF_8);
                var source = new JavaSourceSnapshot("demo", commit.name(), blob.name(), path, text);
                for (var type : parser.extract(source, config).types()) {
                    if (type.kind() != JavaSourceStructure.TypeKind.CLASS) {
                        continue;
                    }
                    var id = path + "@" + type.startPosition();
                    declarations.put(id, type);
                    documents.add(new JavaFileSearchDocument("demo", id, commit.name(),
                            blob.name(), path, "", "java", Map.of(field, type.name())));
                }
            }
        }

        try (var index = JavaFileSearchIndex.build(documents)) {
            var query = new JavaFileSearchQuery("demo", null, "java", term,
                    Map.of(field, 1f), 0, 20);
            var hits = index.search(query);
            if (hits.isEmpty()) {
                System.out.println("No matching class.");
            }
            for (var hit : hits) {
                var type = declarations.get(hit.documentId());
                System.out.printf("%s  %s:%d%n", type.name(), hit.path(), type.startLine());
            }
        }
    }
}
