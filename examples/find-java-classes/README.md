# Find Java classes in a Git commit

Run this standalone example with JDK 21 or newer and Maven 3.9.x. The POM uses the published Java Analysis 0.12.2 library from Maven Central. The example runs without a database or an Eclipse installation.

## Run the sample

Open the directory containing this POM (`examples/find-java-classes` in the project) and run:

```sh
mvn -q compile exec:java
```

JGit creates a temporary repository, commits the bundled `policy/Policies.java`, and searches its HEAD for `Approval`. The output on standard output is:

```text
ExpenseApproval  policy/Policies.java:3
TravelApproval  policy/Policies.java:4
```

Try a word from just one class name, then one that no class declares:

```sh
mvn -q compile exec:java -Dexec.args="Expense"
mvn -q compile exec:java -Dexec.args="Missing"
```

The first query prints the ExpenseApproval line. The second prints `No matching class.` The class `Receipt` mentions `"Approval"` in a string. That literal never enters the class-name field.

## Search an existing repository

From the example directory, pass a Git checkout and a term as separate arguments. For example, if the checkout is a sibling directory named `release-0.12.2`, run:

```sh
mvn -q compile exec:java -Dexec.args="../release-0.12.2 Indexer"
```

The program reads regular UTF-8 Java files from HEAD. It leaves the checkout untouched. Local edits become searchable after a commit. The sample repository is removed automatically when you run without a repository argument.

## Read the code

- [ClassSearchDemo.java](src/main/java/example/ClassSearchDemo.java) opens the given checkout or creates the sample commit.
- [FindClasses.java](src/main/java/example/FindClasses.java) asks Eclipse JDT for named class declarations, then builds one Lucene document per declaration. The field `SIMPLE_CLASS_NAME` supports identifier components such as `Approval`. Each result includes the Git path and the line where JDT starts the declaration, which can include a leading Javadoc comment.
- [Policies.java](src/main/resources/policy/Policies.java) contains the three sample classes.
- [pom.xml](pom.xml) declares the one library dependency and the Maven plugins.

Each invocation builds a fresh in-memory index and prints up to 20 results. The syntax-only Java 21 parser needs no application classpath. This demonstration searches declarations in one commit. A search for references across versions uses a different analysis.
