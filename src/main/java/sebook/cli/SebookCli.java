package sebook.cli;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import sebook.crypto.Vault;
import sebook.crypto.VaultException;
import sebook.tree.AmbiguousPathException;
import sebook.tree.Match;
import sebook.tree.MatchKind;
import sebook.tree.MergeStats;
import sebook.tree.NodeTree;
import sebook.tree.NodeTreeException;

/**
 * Interactive command-line front end for a sebook: a personal notebook of
 * password-protected JSON notes.
 *
 * <p>Data lives in memory as a {@link NodeTree}; it is encrypted with
 * {@link Vault} and written to a single binary file only on {@code .save}.
 * Plaintext reaches the disk only through an explicit {@code .export}.</p>
 */
public final class SebookCli {

    private static final String DEFAULT_VAULT = "sebook.vault";
    private static final int MAX_PASSWORD_ATTEMPTS = 3;

    private final Console console = System.console();
    private final BufferedReader stdin = console == null
            ? new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))
            : null;
    private final PrintStream out = System.out;

    private Path vaultPath;
    private NodeTree tree;

    public static void main(String[] args) {
        Path path = Path.of(args.length > 0 ? args[0] : DEFAULT_VAULT);
        try {
            new SebookCli().run(path);
        } catch (Exception e) {
            System.err.println("fatal: " + e.getMessage());
            System.exit(1);
        }
    }

    private void run(Path path) throws IOException, VaultException, NodeTreeException {
        this.vaultPath = path.toAbsolutePath();

        out.println("== sebook :: encrypted notebook ==");
        out.println("vault: " + vaultPath);

        if (Files.exists(vaultPath)) {
            if (!loadExisting()) {
                return;
            }
        } else {
            if (!createNew()) {
                return;
            }
            out.println("new vault created in memory. use .save to write it to disk.");
        }

        out.println("type .help for commands.");
        out.println(tree.pwd());
        list(false, false);
        loop();
    }

    // ---------------------------------------------------------------------
    // Startup
    // ---------------------------------------------------------------------

    private boolean loadExisting() throws VaultException, IOException, NodeTreeException {
        if (!Files.isRegularFile(vaultPath)) {
            throw new VaultException("not a regular file: " + vaultPath);
        }
        for (int attempt = 1; attempt <= MAX_PASSWORD_ATTEMPTS; attempt++) {
            char[] password = readPassword("password: ");
            if (password == null) {
                out.println("cancelled.");
                return false;
            }
            try {
                byte[] plain = Vault.decryptFromFile(vaultPath, password);
                try {
                    tree = NodeTree.fromJson(new String(plain, StandardCharsets.UTF_8));
                } finally {
                    Vault.wipe(plain);
                }
                out.println("vault unlocked.");
                return true;
            } catch (VaultException e) {
                out.println("cannot unlock: " + e.getMessage());
            } finally {
                Vault.wipe(password);
            }
        }
        out.println("too many failed attempts.");
        return false;
    }

    private boolean createNew() throws IOException, NodeTreeException, VaultException {
        char[] first = readPassword("new password: ");
        if (first == null) {
            return false;
        }
        char[] second = readPassword("repeat password: ");
        if (second == null || !Arrays.equals(first, second)) {
            Vault.wipe(first);
            Vault.wipe(second);
            out.println("passwords do not match.");
            return false;
        }
        Vault.wipe(second);
        if (first.length < 8) {
            Vault.wipe(first);
            out.println("password must be at least 8 characters.");
            return false;
        }
        tree = new NodeTree();
        try {
            saveVerified(first);
        } finally {
            Vault.wipe(first);
        }
        return true;
    }

    // ---------------------------------------------------------------------
    // REPL
    // ---------------------------------------------------------------------

    private void loop() throws IOException {
        while (true) {
            out.print(prompt() + "> ");
            out.flush();
            String line = readLine();
            if (line == null) {
                out.println();
                shutdown();
                return;
            }
            line = line.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (!line.startsWith(".")) {
                out.println("commands start with '.'; type .help for help.");
                continue;
            }
            boolean shouldExit;
            try {
                shouldExit = dispatch(line);
            } catch (NodeTreeException e) {
                out.println("error: " + e.getMessage());
                shouldExit = false;
            } catch (VaultException e) {
                out.println("vault error: " + e.getMessage());
                shouldExit = false;
            } catch (IOException e) {
                out.println("i/o error: " + e.getMessage());
                shouldExit = false;
            }
            if (shouldExit) {
                if (tree.isDirty()) {
                    out.println("WARNING: unsaved changes were discarded.");
                }
                return;
            }
        }
    }

    private boolean dispatch(String line) throws NodeTreeException, VaultException, IOException {
        String[] parts = tokenize(line);
        String cmd = parts[0].toLowerCase(Locale.ROOT);
        String[] args = Arrays.copyOfRange(parts, 1, parts.length);
        switch (cmd) {
            case ".help", ".h", ".?" -> { help(); return false; }
            case ".cd" -> {
                if (args.length == 0) {
                    tree.cd("/");
                    out.println(tree.pwd());
                    list(false, false);
                } else {
                    cdWithFuzzy(args[0]);
                }
                return false;
            }
            case ".pwd" -> { out.println(tree.pwd()); return false; }
            case ".ls" -> { list(false); return false; }
            case ".ll" -> { list(true); return false; }
            case ".grep" -> { requireArgs(cmd, args, 1); doGrep(args[0]); return false; }
            case ".set" -> { requireArgs(cmd, args, 2); doSet(args); return false; }
            case ".get", ".cat" -> { requireArgs(cmd, args, 1); doGet(args[0]); return false; }
            // .rm deletes a value or a directory; the target's own kind decides
            case ".rm", ".rmdir" -> { requireArgs(cmd, args, 1); doDelete(args); return false; }
            case ".mkdir" -> { requireArgs(cmd, args, 1); doMkdir(args[0]); return false; }
            case ".pass" -> { doPass(args); return false; }
            case ".save" -> { doSave(); return false; }
            case ".export" -> { requireArgs(cmd, args, 1); doExport(Path.of(args[0])); return false; }
            case ".import" -> { requireArgs(cmd, args, 1); doImport(args[0]); return false; }
            case ".discard", ".reload" -> { doDiscard(); return false; }
            case ".exit", ".quit", ".q" -> { return confirmExit(); }
            default -> { out.println("unknown command: " + cmd + " (try .help)"); return false; }
        }
    }

    private void shutdown() throws IOException {
        if (tree != null && tree.isDirty()) {
            out.println("unsaved changes were discarded.");
        }
    }

    private boolean confirmExit() throws IOException {
        if (tree.isDirty()) {
            out.print("unsaved changes. exit anyway? [y/N] ");
            if (!isYes(readLine())) {
                return false;
            }
        }
        return true;
    }

    // ---------------------------------------------------------------------
    // Commands
    // ---------------------------------------------------------------------

    private void cdWithFuzzy(String target) throws NodeTreeException {
        try {
            tree.cd(target);
            out.println(tree.pwd());
            list(false, false);
        } catch (AmbiguousPathException e) {
            showAmbiguous(e);
        }
    }

    private void showAmbiguous(AmbiguousPathException e) {
        out.println("ambiguous name, candidates:");
        List<String> c = e.candidates();
        for (int i = 0; i < c.size(); i++) {
            out.println("  " + (i + 1) + ") " + c.get(i));
        }
        out.println("use the exact name or .cd with a longer path.");
    }

    /**
     * Generates a random password of the requested length, guaranteed to contain
     * at least one character from each category: lowercase, uppercase, digits and
     * symbols. Uses {@link java.security.SecureRandom}.
     */
    private void doPass(String[] args) throws NodeTreeException {
        String spec = args.length == 0 ? "16" : args[0];
        int length;
        try {
            length = Integer.parseInt(spec);
        } catch (NumberFormatException e) {
            throw new NodeTreeException("usage: .pass <length>  (e.g. .pass 20)");
        }
        if (length < 4 || length > 256) {
            throw new NodeTreeException("password length must be between 4 and 256");
        }
        out.println(generatePassword(length));
    }

    private static final String LOWER = "abcdefghijkmnopqrstuvwxyz";
    private static final String UPPER = "ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final String DIGITS = "23456789";
    private static final String SYMBOLS = "!@#$%^&*()-_=+[]{};:,.?/";
    private static final java.security.SecureRandom SECURE_RANDOM = new java.security.SecureRandom();

    public static String generatePassword(int length) {
        String[] pools = {LOWER, UPPER, DIGITS, SYMBOLS};
        String all = LOWER + UPPER + DIGITS + SYMBOLS;
        char[] result = new char[length];
        // one guaranteed character per category
        for (int i = 0; i < pools.length; i++) {
            result[i] = pick(pools[i]);
        }
        for (int i = pools.length; i < length; i++) {
            result[i] = pick(all);
        }
        // Fisher-Yates shuffle so the guaranteed characters are not always first
        for (int i = length - 1; i > 0; i--) {
            int j = SECURE_RANDOM.nextInt(i + 1);
            char tmp = result[i];
            result[i] = result[j];
            result[j] = tmp;
        }
        return new String(result);
    }

    private static char pick(String pool) {
        return pool.charAt(SECURE_RANDOM.nextInt(pool.length()));
    }

    private void doSet(String[] args) throws NodeTreeException {
        String key = args[0];
        // every value is stored verbatim as a string: leading zeros, "true"
        // and "123" are never reinterpreted, so what you type is what you get
        String raw = String.join(" ", Arrays.copyOfRange(args, 1, args.length));
        tree.set(key, JsonNodeFactory.instance.textNode(raw));
        out.println("set " + key + "  [dirty]");
        // confirm the result right away instead of leaving the user to .ls
        list(false, false);
    }

    /**
     * Deletes whatever sits under {@code name}: a value, or a directory with
     * everything below it. The kind is taken from the entry itself instead of
     * from the command name.
     */
    private void doDelete(String[] args) throws NodeTreeException, IOException {
        String name = args[0];
        boolean force = args.length > 1 && args[1].equals("--force");
        if (tree.hasValue(name)) {
            tree.clear(name);
            out.println("removed value " + name + "  [dirty]");
            return;
        }
        if (!tree.hasChild(name)) {
            out.println("no such node: " + name);
            return;
        }
        if (!force) {
            out.print("delete directory '" + name + "' and everything below it? [y/N] ");
            if (!isYes(readLine())) {
                out.println("cancelled.");
                return;
            }
        }
        tree.rmdir(name);
        out.println("deleted directory " + name + "  [dirty]");
    }

    private void doMkdir(String name) throws NodeTreeException {
        tree.mkdir(name);
        String base = tree.pwd().equals("/") ? "/" : tree.pwd() + "/";
        out.println("created node " + base + name + "  [dirty]");
    }

    private void doSave() throws VaultException, IOException {
        char[] first = readPassword("password: ");
        if (first == null) {
            out.println("cancelled.");
            return;
        }
        try {
            char[] second = readPassword("repeat password: ");
            if (second == null) {
                out.println("cancelled.");
                return;
            }
            boolean same = Arrays.equals(first, second);
            Vault.wipe(second);
            if (!same) {
                out.println("passwords do not match, nothing saved.");
                return;
            }
            if (first.length == 0) {
                out.println("password must not be empty.");
                return;
            }
            saveVerified(first);
        } finally {
            Vault.wipe(first);
        }
    }

    /**
     * Encrypts the tree, decrypts it again in memory to prove the password can
     * reopen the data, and only then writes the file. On any failure nothing is
     * written.
     *
     * <p>Ownership of {@code password} stays with the caller; this method never
     * wipes it.</p>
     */
    private void saveVerified(char[] password) throws VaultException, IOException {
        byte[] plain = tree.toJson().getBytes(StandardCharsets.UTF_8);
        byte[] encrypted = null;
        byte[] verified = null;
        try {
            encrypted = Vault.encrypt(plain, password);
            verified = Vault.decrypt(encrypted, password);
            if (!Arrays.equals(plain, verified)) {
                throw new VaultException("verification failed, nothing saved");
            }
            Vault.writeAtomically(vaultPath, encrypted);
            tree.markClean();
            out.println("saved to " + vaultPath + " (encrypted, verified).");
        } finally {
            Vault.wipe(plain);
            Vault.wipe(encrypted);
            Vault.wipe(verified);
        }
    }

    private void doExport(Path target) throws IOException, VaultException {
        out.println("!! .export writes DECRYPTED JSON to disk: " + target.toAbsolutePath());
        out.print("type 'yes' to continue: ");
        String answer = readLine();
        if (answer == null || !answer.strip().equalsIgnoreCase("yes")) {
            out.println("cancelled.");
            return;
        }
        byte[] plain = tree.toJson().getBytes(StandardCharsets.UTF_8);
        try {
            Vault.writeAtomically(target.toAbsolutePath(), plain);
            out.println("exported plaintext JSON to " + target.toAbsolutePath());
            out.println("remember to delete it when you are done.");
        } finally {
            Vault.wipe(plain);
        }
    }

    /**
     * Merges a plaintext notebook JSON file into the working tree.
     *
     * <p>The import is atomic: it is merged into a copy first, so an invalid or
     * unreadable file leaves the current notebook untouched even halfway
     * through.</p>
     */
    private void doImport(String file) throws IOException, NodeTreeException {
        Path source = Path.of(file);
        if (!Files.isRegularFile(source)) {
            out.println("no such file: " + source.toAbsolutePath());
            return;
        }
        byte[] plain = Files.readAllBytes(source);
        NodeTree imported;
        try {
            imported = NodeTree.fromJson(new String(plain, StandardCharsets.UTF_8));
        } catch (NodeTreeException e) {
            throw new NodeTreeException("cannot import " + source.toAbsolutePath() + ": " + e.getMessage());
        } finally {
            Vault.wipe(plain);
        }
        NodeTree candidate = tree.copy();
        MergeStats stats = candidate.merge(imported);
        if (!stats.changed()) {
            out.println("import: nothing changed, the notebook already contains everything.");
            return;
        }
        tree = candidate;
        out.println("imported " + source.toAbsolutePath());
        out.println("  " + stats.describe());
        out.println("[dirty] use .save to write the merged notebook.");
    }

    private void doDiscard() throws IOException, NodeTreeException, VaultException {
        if (!tree.isDirty()) {
            out.println("no unsaved changes.");
            return;
        }
        out.print("discard all unsaved changes? [y/N] ");
        if (!isYes(readLine())) {
            out.println("cancelled.");
            return;
        }
        char[] password = readPassword("password: ");
        if (password == null) {
            out.println("cancelled.");
            return;
        }
        try {
            byte[] plain = Vault.decryptFromFile(vaultPath, password);
            try {
                tree = NodeTree.fromJson(new String(plain, StandardCharsets.UTF_8));
            } finally {
                Vault.wipe(plain);
            }
            out.println("reloaded from disk.");
        } finally {
            Vault.wipe(password);
        }
    }

    // ---------------------------------------------------------------------
    // Rendering
    // ---------------------------------------------------------------------

    private void list(boolean longFormat) {
        list(longFormat, true);
    }

    private void list(boolean longFormat, boolean showHeader) {
        List<String> children = tree.ls();
        List<String> keys = tree.keys();
        if (showHeader) {
            out.println(tree.pwd() + "   ts=" + fmtTs(tree.ts()) + (tree.isDirty() ? "   [dirty]" : ""));
        }
        if (children.isEmpty() && keys.isEmpty()) {
            out.println("  (empty)");
            return;
        }
        for (String c : children) {
            ObjectNode child = (ObjectNode) tree.current().get(c);
            long ts = child.path(NodeTree.TS).asLong();
            out.println("  [dir ] " + c + "/" + (longFormat ? "   ts=" + fmtTs(ts) : ""));
        }
        for (String k : keys) {
            // each value node carries its own ts; show that, not the parent's
            JsonNode entry = tree.entry(k);
            long ts = entry.path(NodeTree.TS).asLong();
            JsonNode v = entry.get(NodeTree.VAL);
            // both .ls and .ll squeeze values to one line: a long or multi-line
            // value in the list would wreck the columns. .get prints it whole.
            out.println("  [val ] " + k + " = " + preview(v) + (longFormat ? "   ts=" + fmtTs(ts) : ""));
        }
    }

    /**
     * Prints one entry with its complete, untruncated payload. Unlike
     * {@link #list(boolean)} nothing is shortened and line breaks are kept, so
     * this is the way to read a value that {@code .ls} only previews.
     */
    /**
     * Renders {@code target} exactly as {@code .get} prints it: the payload's
     * full text with nothing truncated and line breaks kept, or
     * {@code "<dir /path>"} when the target is a directory.
     *
     * <p>Useful for tooling that needs a value in full without parsing the
     * REPL's listing output.</p>
     *
     * @throws NodeTreeException if the path cannot be resolved
     */
    public static String renderValue(NodeTree tree, String target) throws NodeTreeException {
        Segment found = resolveTarget(tree, target);
        if (NodeTree.isDirectory(found.node())) {
            return "<dir " + found.path() + ">";
        }
        JsonNode payload = found.payload();
        return payload == null || payload.isNull() ? "(null)"
                : payload.isTextual() ? payload.asText() : payload.toPrettyString();
    }

    private void doGet(String target) throws NodeTreeException {
        Segment found = resolveTarget(tree, target);
        long ts = found.node().path(NodeTree.TS).asLong();
        JsonNode payload = found.payload();
        if (NodeTree.isDirectory(found.node())) {
            int n = childCount(found.node());
            out.println("directory " + found.path() + "   ts=" + fmtTs(ts)
                    + "   (" + n + (n == 1 ? " entry" : " entries") + " below)");
            out.println("use .ll inside it to list its contents; .export writes the whole notebook");
            return;
        }
        out.println(found.path() + "   ts=" + fmtTs(ts) + "   (" + describePayload(payload) + ")");
        if (payload == null || payload.isNull()) {
            out.println("(null)");
        } else if (payload.isTextual()) {
            // text is the common case and is printed bare, never JSON-quoted
            out.println(payload.asText());
        } else {
            out.println(payload.toPrettyString());
        }
    }

    /**
     * Searches every value (case-insensitive) for text matching {@code query}.
     * Text payloads match on their content; other JSON payloads match on their
     * compact serialisation, which also finds numbers, booleans and keys.
     */
    private void doGrep(String query) throws NodeTreeException {
        String needle = query.toLowerCase(Locale.ROOT);
        List<String> hits = new ArrayList<>();
        for (String path : allValuePaths(tree.resolvePathExact("/"))) {
            JsonNode payload = NodeTree.payload(tree.nodeAt(path));
            if (corpusOf(payload).toLowerCase(Locale.ROOT).contains(needle)) {
                hits.add(path);
            }
        }
        if (hits.isEmpty()) {
            out.println("no value matches " + query);
            return;
        }
        hits.sort(String::compareTo);
        out.println(hits.size() + " value" + (hits.size() == 1 ? "" : "s") + " matching " + query + ":");
        for (String path : hits) {
            JsonNode node = tree.nodeAt(path);
            JsonNode payload = NodeTree.payload(node);
            String oneLine = preview(payload).replace('\n', ' ');
            out.println("  " + path + " = " + oneLine);
        }
        out.println("use .get <path> to read a value in full");
    }

    private static String corpusOf(JsonNode payload) {
        if (payload == null) {
            return "";
        }
        return payload.isTextual() ? payload.asText() : payload.toString();
    }

    /**
     * Absolute paths of every value reachable from the directory at
     * {@code dir}, in path order.
     */
    private List<String> allValuePaths(List<String> dir) throws NodeTreeException {
        List<String> out = new ArrayList<>();
        String base = treePathOf(dir);
        ObjectNode node = tree.nodeAt(base);
        for (Map.Entry<String, JsonNode> e : node.properties()) {
            String name = e.getKey();
            if (name.equals(NodeTree.TS) || name.equals(NodeTree.NT) || name.equals(NodeTree.VAL)) {
                continue;
            }
            String child = joinPath(base, name);
            if (NodeTree.isValue(e.getValue())) {
                out.add(child);
            } else if (NodeTree.isDirectory(e.getValue())) {
                out.addAll(allValuePaths(append(dir, name)));
            }
        }
        return out;
    }

    private static List<String> append(List<String> dir, String name) {
        List<String> next = new ArrayList<>(dir);
        next.add(name);
        return next;
    }

    /** Number of directories and values at and anywhere below {@code node}. */
    private static int childCount(ObjectNode node) {
        int n = 0;
        for (Map.Entry<String, JsonNode> e : node.properties()) {
            String name = e.getKey();
            if (name.equals(NodeTree.TS) || name.equals(NodeTree.NT) || name.equals(NodeTree.VAL)) {
                continue;
            }
            n++;
            if (NodeTree.isDirectory(e.getValue())) {
                n += childCount((ObjectNode) e.getValue());
            }
        }
        return n;
    }

    private static String describePayload(JsonNode payload) {
        if (payload == null) {
            return "no payload";
        }
        if (payload.isTextual()) {
            return payload.asText().length() + " chars";
        }
        return payload.getNodeType().name().toLowerCase(Locale.ROOT) + ", "
                + payload.toString().length() + " chars of json";
    }

    /** An entry found by {@link #resolveTarget}: absolute path plus its node. */
    private record Segment(String path, ObjectNode node) {
        JsonNode payload() {
            return NodeTree.payload(node);
        }
    }

    /**
     * Resolves a path that may end at a value (which {@link NodeTree#cd}
     * refuses). All but the last segment must be directories. The last segment
     * is tried exactly first; failing that it is resolved with
     * {@link NodeTree#match(String)} from the working node and then from each
     * ancestor, so a bare name finds a value anywhere nearby.
     */
    private static Segment resolveTarget(NodeTree tree, String target) throws NodeTreeException {
        String raw = target.strip();
        if (raw.isEmpty()) {
            throw new NodeTreeException("usage: .get <path|name>  (see .help)");
        }
        int slash = raw.lastIndexOf('/');
        String parentPart = slash < 0 ? null : raw.substring(0, slash);
        String leaf = slash < 0 ? raw : raw.substring(slash + 1);
        List<String> parentPath = tree.resolve(parentPart);
        String base = treePathOf(parentPath);
        if (leaf.isEmpty() || leaf.equals(".") || leaf.equals("..")) {
            return new Segment(treePathOf(tree.resolve(raw)), tree.nodeAt(raw));
        }
        ObjectNode parent = tree.nodeAt(base);
        JsonNode node = parent.get(leaf);
        String path = joinPath(base, leaf);
        if (node == null) {
            // exact name not in that place: hunt for it near the working node
            for (List<String> dir : ancestors(parentPath)) {
                ObjectNode holder = tree.nodeAt(treePathOf(dir));
                Match m = matchIn(tree, dir, leaf);
                if (m.kind() == MatchKind.FUZZY_AMBIGUOUS) {
                    throw new AmbiguousPathException("ambiguous name '" + leaf + "'", m.candidates());
                }
                if (!m.isResolved()) {
                    continue;
                }
                node = holder.get(m.matched());
                path = joinPath(treePathOf(dir), m.matched());
                break;
            }
        }
        if (node == null || !node.isObject()) {
            throw new NodeTreeException("no such value or directory: '" + target + "'");
        }
        return new Segment(path, (ObjectNode) node);
    }

    /** The given directory first, then each of its ancestors up to the root. */
    private static List<List<String>> ancestors(List<String> dir) {
        List<List<String>> out = new ArrayList<>();
        for (int i = dir.size(); i >= 0; i--) {
            out.add(dir.subList(0, i));
        }
        return out;
    }

    /**
     * Fuzzy-matches {@code name} among the children of {@code dir}. NodeTree
     * only matches the working node, so this briefly changes directory and
     * restores it; navigation never modifies the tree.
     */
    private static Match matchIn(NodeTree tree, List<String> dir, String name) throws NodeTreeException {
        String saved = tree.pwd();
        try {
            tree.cd(treePathOf(dir));
            return tree.match(name);
        } finally {
            tree.cd(saved);
        }
    }

    /** Mirrors NodeTree's internal path rendering: "/" or "/a/b". */
    private static String treePathOf(List<String> segments) {
        return segments.isEmpty() ? "/" : "/" + String.join("/", segments);
    }

    private static String joinPath(String base, String name) {
        return base.equals("/") ? "/" + name : base + "/" + name;
    }

    /**
     * One-line, shortened rendering of a value for the listing: text as-is,
     * other JSON compact, long values cut at 60 characters and line breaks
     * escaped. {@code .get} uses {@link #renderValue} instead, which keeps the
     * payload whole.
     */
    private static String preview(JsonNode v) {
        String s = v == null || v.isNull() ? "(null)" : v.isTextual() ? v.asText() : v.toString();
        if (s.length() > 60) {
            s = s.substring(0, 57) + "...";
        }
        return s.replace("\n", "\\n");
    }

    /** Formats an epoch-millis timestamp in the machine's local time zone. */
    private static String fmtTs(long millis) {
        java.time.format.DateTimeFormatter fmt = java.time.format.DateTimeFormatter
                .ofPattern("yyyy-MM-dd HH:mm:ss")
                .withZone(java.time.ZoneId.systemDefault());
        return fmt.format(java.time.Instant.ofEpochMilli(millis)) + " "
                + java.time.ZoneId.systemDefault().getRules()
                        .getOffset(java.time.Instant.ofEpochMilli(millis));
    }

    private void help() {
        out.println("""
                navigation
                  .cd <path|name>     change directory and list its contents
                                      (fuzzy names allowed, / .. . supported;
                                       values cannot be entered)
                  .pwd                print current path
                  .ls                 list subdirectories and values of current node
                  .ll                 same as .ls with each node's own timestamp
                                      (values stay shortened; use .get for the
                                      full text)
                  .get <path|name>    print one value in full: no truncation, line
                                      breaks kept, never JSON-quoted (alias .cat)
                  .grep <text>        show the path of every value containing text
                                      anywhere in the notebook
                editing
                  .set <key> <value>  set a value; stored as text exactly as typed,
                                      then the current node is listed
                  .rm <name> [--force] delete a value or directory; a directory
                                      asks for confirmation unless --force
                  .mkdir <name>       create a subdirectory
                persistence
                  .save               encrypt and write the vault file (asks for the
                                      password twice and verifies it before writing)
                  .export <file>      export DECRYPTED json (asks for confirmation)
                  .import <file>      merge a plaintext json notebook into this one
                                      (newer nodes win; nothing changes if the
                                      file cannot be read)
                  .discard            drop unsaved changes and reload from disk
                other
                  .pass <length>      generate a random password (letters, digits, symbols)
                  .help   .exit

                tip: quote values with spaces, e.g.  .set title "my long title"
                """);
    }

    // ---------------------------------------------------------------------
    // Input helpers
    // ---------------------------------------------------------------------

    private String prompt() {
        return tree == null ? "?" : tree.pwd();
    }

    private String readLine() throws IOException {
        if (console != null) {
            String s = console.readLine();
            return s;
        }
        return stdin.readLine();
    }

    private char[] readPassword(String prompt) throws IOException {
        if (console != null) {
            char[] c = console.readPassword(prompt);
            return c;
        }
        out.print(prompt);
        out.flush();
        String line = stdin.readLine();
        return line == null ? null : line.toCharArray();
    }

    private static boolean isYes(String s) {
        return s != null && (s.strip().equalsIgnoreCase("y") || s.strip().equalsIgnoreCase("yes"));
    }

    private static void requireArgs(String cmd, String[] args, int n) throws NodeTreeException {
        if (args.length < n) {
            throw new NodeTreeException("usage error for " + cmd + " (see .help)");
        }
    }

    /** Splits on whitespace, honouring double quotes. */
    static String[] tokenize(String line) {
        List<String> tokens = new java.util.ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        boolean hasToken = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') {
                inQuotes = !inQuotes;
                hasToken = true;
            } else if (Character.isWhitespace(c) && !inQuotes) {
                if (hasToken) {
                    tokens.add(cur.toString());
                    cur.setLength(0);
                    hasToken = false;
                }
            } else {
                cur.append(c);
                hasToken = true;
            }
        }
        if (hasToken) {
            tokens.add(cur.toString());
        }
        return tokens.toArray(new String[0]);
    }

}
