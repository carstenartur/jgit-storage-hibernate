/* SPDX-License-Identifier: BSD-3-Clause */
package example;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.util.FileUtils;

public final class ClassSearchDemo {
    public static void main(String[] args) throws Exception {
        if (args.length > 2) {
            throw new IllegalArgumentException("Usage: [term] or <repository> <term>");
        }
        if (args.length == 2) {
            try (var git = Git.open(new File(args[0]))) {
                FindClasses.printMatches(git.getRepository(), args[1]);
            }
            return;
        }

        String term = args.length == 0 ? "Approval" : args[0];
        var directory = Files.createTempDirectory("javapro-class-search-");
        try {
            var file = directory.resolve("policy/Policies.java");
            Files.createDirectories(file.getParent());
            try (var source = ClassSearchDemo.class.getResourceAsStream("/policy/Policies.java")) {
                if (source == null) {
                    throw new IOException("Missing sample resource /policy/Policies.java");
                }
                Files.copy(source, file);
            }
            try (var git = Git.init().setDirectory(directory.toFile()).call()) {
                var author = new PersonIdent("Demo", "demo@example.invalid");
                git.add().addFilepattern("policy/Policies.java").call();
                git.commit().setAuthor(author).setCommitter(author).setSign(false)
                        .setMessage("Add policy classes").call();
                FindClasses.printMatches(git.getRepository(), term);
            }
        } finally {
            FileUtils.delete(directory.toFile(), FileUtils.RECURSIVE | FileUtils.RETRY);
        }
    }
}
