package com.sshsaver;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/** Started by run.sh, which provides the servers and keys. */
public class SshTest {
    private interface Body { void run() throws Exception; }

    private static File tmp, home, uploads;
    private static String user;
    private static int both, rsaOnly, other;
    private static int passed, failed;

    public static void main(String[] a) throws Exception {
        tmp = new File(a[0]).getCanonicalFile();
        home = new File(tmp, "home");
        uploads = new File(tmp, "up*loads [é]?");
        user = a[1];
        both = Integer.parseInt(a[2]);
        rsaOnly = Integer.parseInt(a[3]);
        other = Integer.parseInt(a[4]);

        test("names are sanitised", SshTest::names);
        test("setup: ed25519 key, pin matches ssh-keygen", SshTest::pin);
        test("setup: rsa key", () -> eq(uploads.getPath(), Ssh.setup(draft("rsa", uploads.getPath())).folder));
        test("setup: keys with a passphrase", SshTest::passphrases);
        test("setup: unusable and unauthorised keys", SshTest::badKeys);
        test("setup: default folder", SshTest::defaultFolder);
        test("setup: given folder", SshTest::givenFolder);
        test("host key: changed key is rejected before login", SshTest::changedHostKey);
        test("host key: enforced in setup, kept after NoFolderException", SshTest::draftHostKey);
        test("host key: a type added later is fine", SshTest::addedHostKey);
        test("upload: contents, empty and large", SshTest::contents);
        test("upload: wrong size hint", SshTest::sizeHint);
        test("upload: never overwrites", SshTest::collisions);
        test("upload: odd names", SshTest::oddNames);
        test("upload: failing stream leaves nothing behind", SshTest::failingStream);
        test("upload: aborted transfer leaves nothing behind", SshTest::abortedTransfer);
        test("dropped connection: .part removed by the next one", SshTest::droppedConnection);
        test("upload: folder not writable or gone", SshTest::badFolder);
        test("recent", SshTest::recent);
        test("connection errors", SshTest::connectionErrors);
        test("About: compareVersions", SshTest::versions);
        test("About: issue link", SshTest::issue);

        System.out.println(passed + " passed, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }

    // --- tests ---

    private static void names() {
        eq("a_b_c.txt", Ssh.cleanName("a/b\\c.txt"));
        eq(".._.._etc_passwd", Ssh.cleanName("../../etc/passwd"));
        eq("a_b_c", Ssh.cleanName("a\0b\nc"));
        for (String s : new String[]{null, "", "  ", ".", "..", " .. "}) eq("file", Ssh.cleanName(s));
        eq(".bashrc (1)", Ssh.numbered(".bashrc", 1));
        eq("a (2).txt", Ssh.numbered("a.txt", 2));
        eq("no ext (1)", Ssh.numbered("no ext", 1));
        StringBuilder emoji = new StringBuilder();
        for (int i = 0; i < 100; i++) emoji.append("😀");
        String cut = Ssh.cleanName(emoji + ".jpeg");
        check(cut.endsWith("😀.jpeg") && cut.getBytes(StandardCharsets.UTF_8).length <= 200, cut);
    }

    private static void pin() throws Exception {
        Config c = Ssh.setup(draft("ed25519", uploads.getPath()));
        String[] pub = read(new File(tmp, "keys/host_ed25519.pub")).split(" ");
        eq(pub[0] + " " + pub[1].trim(), c.hostKey);
        Process p = new ProcessBuilder("ssh-keygen", "-l", "-f", tmp + "/keys/host_ed25519.pub").start();
        byte[] out = new byte[1000];
        eq(new String(out, 0, p.getInputStream().read(out), StandardCharsets.UTF_8).split(" ")[1], c.fingerprint);
        try (Ssh ssh = Ssh.open(c)) { ssh.recent(1); }
    }

    private static void passphrases() throws Exception {
        for (String key : new String[]{"locked", "locked_pem"}) {
            Config d = draft(key, uploads.getPath());
            fails("needs a passphrase", () -> Ssh.setup(d));
            d.passphrase = "wrong";
            fails("Wrong passphrase", () -> Ssh.setup(d));
            d.passphrase = "pass phrase é";
            Ssh.open(Ssh.setup(d)).close();
        }
    }

    private static void badKeys() throws Exception {
        fails("Login failed", () -> Ssh.setup(draft("stranger", "")));
        fails("public key", () -> Ssh.setup(draft("ed25519.pub", "")));
        Config d = draft("ed25519", "");
        d.privateKey = "secret junk".getBytes(StandardCharsets.UTF_8);
        Throwable t = fails("Not a usable private key", () -> Ssh.setup(d));
        for (; t != null; t = t.getCause()) check(!String.valueOf(t.getMessage()).contains("junk"), "key data in " + t);
        d.privateKey = null;
        fails("No password or private key", () -> Ssh.setup(d));
    }

    private static void defaultFolder() throws Exception {
        for (String blank : new String[]{null, "", "  "}) {
            try {
                Ssh.setup(draft("ed25519", blank));
                throw new AssertionError("no NoFolderException");
            } catch (Ssh.NoFolderException expected) {}
        }
        write(new File(home, "Downloads"), "a file, not a folder");
        for (String d : new String[]{"Download", "downloads"}) { // each one takes precedence over those before it
            check(new File(home, d).mkdir(), d);
            eq(new File(home, d).getPath(), Ssh.setup(draft("ed25519", "")).folder);
        }
        check(new File(home, "Downloads").delete() && new File(home, "Downloads").mkdir(), "Downloads");
        eq(home + "/Downloads", Ssh.setup(draft("ed25519", "")).folder);
        for (String d : new String[]{"Download", "downloads", "Downloads"}) check(new File(home, d).delete(), d);
    }

    private static void givenFolder() throws Exception {
        eq(home.getPath(), Ssh.setup(draft("ed25519", "~")).folder);
        eq(home + "/a/b c", Ssh.setup(draft("ed25519", " ~/a/b c/ ")).folder);
        eq(home + "/rel/*?\\x", Ssh.setup(draft("ed25519", "rel/*?\\x")).folder);
        eq(tmp + "/abs/deep/er", Ssh.setup(draft("ed25519", tmp + "/abs/deep/er")).folder);
        check(new File(home, "a/b c").isDirectory() && new File(home, "rel/*?\\x").isDirectory()
                && new File(tmp, "abs/deep/er").isDirectory(), "folders not made");
        write(new File(home, "plain"), "x");
        fails("Not a folder", () -> Ssh.setup(draft("ed25519", "plain/sub")));
    }

    private static void changedHostKey() throws Exception {
        Config c = Ssh.setup(draft("ed25519", uploads.getPath()));
        c.port = other;
        fails("host key has changed", () -> Ssh.open(c));
        c.password = "hunter2";
        fails("host key has changed", () -> Ssh.open(c));
        c.hostKey = Ssh.setup(withPort(draft("ed25519", uploads.getPath()), rsaOnly)).hostKey; // type now missing there
        fails("host key has changed", () -> Ssh.open(c));
        // No credentials, not even the user name, reached that server. The log of the good one shows the check works.
        check(!read(new File(tmp, "other.log")).contains("userauth-request"), "login was attempted");
        check(read(new File(tmp, "both.log")).contains("userauth-request"), "sshd no longer logs login attempts");
    }

    private static void draftHostKey() throws Exception {
        Config d = draft("ed25519", "");
        try {
            Ssh.setup(d);
            throw new AssertionError("no NoFolderException");
        } catch (Ssh.NoFolderException expected) {}
        eq(Ssh.setup(draft("ed25519", "~")).hostKey, d.hostKey);
        d.folder = "~";
        eq(d.hostKey, Ssh.setup(d).hostKey);
        d.port = other;
        fails("host key has changed", () -> Ssh.setup(d));
    }

    private static void addedHostKey() throws Exception {
        Config c = Ssh.setup(withPort(draft("ed25519", uploads.getPath()), rsaOnly));
        check(c.hostKey.startsWith("ssh-rsa "), c.hostKey);
        c.port = both;
        Ssh.open(c).close();
    }

    private static void contents() throws Exception {
        try (Ssh ssh = ready()) {
            byte[] big = random(9_000_001);
            long[] last = {0};
            eq("big.bin", ssh.upload(new ByteArrayInputStream(big), "big.bin", big.length, n -> {
                check(n > last[0], "progress goes backwards");
                last[0] = n;
            }));
            eq((long) big.length, last[0]);
            check(Arrays.equals(big, bytes("big.bin")), "big.bin differs");
            eq("empty", ssh.upload(new ByteArrayInputStream(new byte[0]), "empty", 0, null));
            eq(0, bytes("empty").length);
            onlyFiles("big.bin", "empty");
        }
    }

    private static void sizeHint() throws Exception {
        try (Ssh ssh = ready()) {
            for (long hint : new long[]{-1, 0, 3, 99_999}) {
                String name = ssh.upload(new ByteArrayInputStream(random(1000)), "hint", hint, null);
                check(Arrays.equals(random(1000), bytes(name)), "hint " + hint);
            }
        }
    }

    private static void collisions() throws Exception {
        try (Ssh ssh = ready()) {
            write(new File(uploads, "a.txt"), "original");
            Files.createSymbolicLink(new File(uploads, "a (1).txt").toPath(), new File(tmp, "nowhere").toPath());
            check(new File(uploads, "a (2).txt").mkdir(), "mkdir");
            eq("a (3).txt", put(ssh, "a.txt", "new"));
            eq("a (4).txt", put(ssh, "a.txt", "newer"));
            eq("original", read(new File(uploads, "a.txt")));
            eq("new", read(new File(uploads, "a (3).txt")));
            check(!new File(tmp, "nowhere").exists(), "wrote through a symlink");
        }
    }

    private static void oddNames() throws Exception {
        String[] names = {"Ünï cödé 日本語 😀.txt", "*", "?.txt", "[a-z]*", "-rf", "$(id) `x` 'q' \"d\";&|",
                "~", "100%.txt", "a:b"};
        try (Ssh ssh = ready()) {
            for (String n : names) {
                eq(n, put(ssh, n, n));
                eq(n, read(new File(uploads, n)));
            }
            eq(".._.._up", put(ssh, "../../up", "x"));
            eq("back_slash", put(ssh, "back\\slash", "x"));
            check(put(ssh, String.join("", java.util.Collections.nCopies(300, "é")) + ".txt", "x").endsWith("é.txt"), "long");
            eq(names.length + 3, uploads.list().length);
            eq(names.length + 2, ssh.recent(100).size()); // all but the hidden ".._.._up"
        }
    }

    private static void failingStream() throws Exception {
        try (Ssh ssh = ready()) {
            for (int after : new int[]{0, 10, 3_000_000}) {
                Exception boom = after == 10 ? new IllegalStateException("boom") : new IOException("boom");
                Throwable t = fails("boom", () -> ssh.upload(failAfter(after, boom), "x.bin", -1, null));
                check(t instanceof Ssh.ReadException && t.getCause() == boom, "got: " + t);
                check(ssh.isAlive(), "alive");
                onlyFiles();
            }
            eq("next", put(ssh, "next", "the connection still works"));
        }
    }

    private static void abortedTransfer() throws Exception {
        try (Ssh ssh = ready()) { // fails inside JSch with replies outstanding, as a full disk would
            fails("stop", () -> ssh.upload(new ByteArrayInputStream(random(5_000_000)), "x.bin", -1, n -> {
                if (n > 2_000_000) throw new IllegalStateException("stop");
            }));
            onlyFiles();
            eq("next", put(ssh, "next", "the connection still works"));
            onlyFiles("next");
        }
    }

    private static void droppedConnection() throws Exception {
        Config c = Ssh.setup(draft("ed25519", uploads.getPath()));
        try (Ssh ssh = ready()) {
            fails("", () -> ssh.upload(new ByteArrayInputStream(random(5_000_000)), "x.bin", -1, n -> {
                if (n > 2_000_000) ssh.close();
            }));
        }
        eq(1, uploads.list().length); // the .part, out of reach
        Ssh.open(c).close();
        onlyFiles();
    }

    private static void badFolder() throws Exception {
        try (Ssh ssh = ready()) {
            check(uploads.setWritable(false), "chmod");
            try {
                fails("Permission denied", () -> put(ssh, "x", "x"));
            } finally {
                check(uploads.setWritable(true), "chmod");
            }
            onlyFiles();
            check(uploads.delete(), "rmdir");
            fails("folder no longer exists", () -> put(ssh, "x", "x"));
            fails("folder no longer exists", () -> ssh.recent(1));
            check(ssh.isAlive(), "alive");
        }
    }

    private static void recent() throws Exception {
        try (Ssh ssh = ready()) {
            eq(0, ssh.recent(5).size());
            String[] names = {"old", "newest", "middle", ".hidden"};
            long[] times = {1_000_000_000_000L, 1_700_000_000_000L, 1_500_000_000_000L, 1_800_000_000_000L};
            for (int i = 0; i < names.length; i++) {
                write(new File(uploads, names[i]), names[i]);
                check(new File(uploads, names[i]).setLastModified(times[i]), "mtime");
            }
            check(new File(uploads, "folder").mkdir(), "mkdir");
            List<Ssh.Entry> all = ssh.recent(5);
            eq(3, all.size());
            eq("newest", all.get(0).name);
            eq("middle", all.get(1).name);
            eq("old", all.get(2).name);
            eq(6L, all.get(0).size);
            eq(times[1], all.get(0).mtimeMs);
            eq(2, ssh.recent(2).size());
        }
    }

    private static void connectionErrors() throws Exception {
        int closed;
        try (ServerSocket s = new ServerSocket(0)) { closed = s.getLocalPort(); }
        fails("Connection refused", () -> Ssh.setup(withPort(draft("ed25519", ""), closed)));
        Ssh ssh = ready();
        ssh.close();
        ssh.close();
        check(!ssh.isAlive(), "alive after close");
        fails("", () -> ssh.recent(1));
        fails("", () -> put(ssh, "x", "x"));
    }

    private static void versions() {
        String[][] same = {{"1.2", "1.2.0"}, {"v1.0.0", "1.0.0"}, {"1.2.0-rc1", "1.2.0"}, {"1.2.0+7", "V1.2"}};
        for (String[] p : same) eq(0, About.compareVersions(p[0], p[1]));
        String[][] newer = {{"1.10.0", "1.9.0"}, {"2", "1.99.99"}, {"v1.0.1", "1.0"}, {"1.0.0.1", "1.0.0"}};
        for (String[] p : newer) {
            check(About.compareVersions(p[0], p[1]) > 0, p[0] + " should be newer than " + p[1]);
            check(About.compareVersions(p[1], p[0]) < 0, p[1] + " should be older than " + p[0]);
        }
        for (String junk : new String[]{"", "?", "latest", "1..2", "1.x"}) {
            try {
                About.compareVersions(junk, "1.0.0");
            } catch (NumberFormatException expected) { continue; }
            throw new AssertionError("accepted \"" + junk + "\"");
        }
    }

    private static void issue() throws Exception {
        String body = About.issueBody("1.2.3", "13", "Acme A&B+ #1 é", "arm64-v8a");
        for (String s : new String[]{"1.2.3", "13", "Acme A&B+ #1 é", "arm64-v8a"}) check(body.contains(s), s + " missing");
        for (String line : new String(Files.readAllBytes(new File(".github/ISSUE_TEMPLATE/bug_report.md").toPath()), StandardCharsets.UTF_8).split("\n"))
            if (line.matches("(\\*\\*|- |<!--).*")) check(body.contains(line.replaceFirst(" \\(.*|:$", "")), "not in the issue body: " + line);
        String url = About.issueUrl(body);
        new java.net.URI(url);
        String start = "https://github.com/asidko/sshsaver/issues/new?template=bug_report.md&body=";
        check(url.startsWith(start), url);
        String encoded = url.substring(start.length());
        check(encoded.matches("[A-Za-z0-9%._*-]+") && encoded.contains("%20"), encoded);
        eq(body, java.net.URLDecoder.decode(encoded, "UTF-8"));
    }

    // --- helpers ---

    private static Config draft(String key, String folder) throws IOException {
        Config c = new Config();
        c.host = "127.0.0.1";
        c.port = both;
        c.user = user;
        c.privateKey = Files.readAllBytes(new File(tmp, "keys/" + key).toPath());
        c.folder = folder;
        return c;
    }

    private static Config withPort(Config c, int port) {
        c.port = port;
        return c;
    }

    /** Connected, with an empty upload folder. */
    private static Ssh ready() throws Exception {
        File[] old = uploads.listFiles();
        if (old != null) for (File f : old) Files.delete(f.toPath());
        return Ssh.open(Ssh.setup(draft("ed25519", uploads.getPath())));
    }

    private static String put(Ssh ssh, String name, String text) throws Exception {
        return ssh.upload(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), name, -1, null);
    }

    private static InputStream failAfter(int bytes, Exception e) {
        return new InputStream() {
            int left = bytes;
            @Override public int read() throws IOException {
                if (left-- > 0) return 1;
                if (e instanceof RuntimeException) throw (RuntimeException) e;
                throw (IOException) e;
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (left <= 0) read();
                int n = Math.min(left, len);
                left -= n;
                return n;
            }
        };
    }

    private static byte[] random(int size) {
        byte[] b = new byte[size];
        new Random(42).nextBytes(b);
        return b;
    }

    private static byte[] bytes(String name) throws IOException { return Files.readAllBytes(new File(uploads, name).toPath()); }

    private static String read(File f) throws IOException { return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8); }

    private static void write(File f, String s) throws IOException {
        try (FileOutputStream out = new FileOutputStream(f)) { out.write(s.getBytes(StandardCharsets.UTF_8)); }
    }

    /** Hidden .part files count too. */
    private static void onlyFiles(String... names) {
        String[] found = uploads.list();
        Arrays.sort(found);
        eq(Arrays.toString(names), Arrays.toString(found));
    }

    /** The body has to fail with this in the message for the user. */
    private static Throwable fails(String message, Body body) {
        try {
            body.run();
        } catch (Exception e) {
            String m = Ssh.message(e);
            if (!m.contains(message)) throw new AssertionError("expected \"" + message + "\", got \"" + m + "\"", e);
            return e;
        }
        throw new AssertionError("did not fail: " + message);
    }

    private static void eq(Object want, Object got) { check(want.equals(got), "expected <" + want + ">, got <" + got + ">"); }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }

    private static void test(String name, Body body) {
        try {
            body.run();
            passed++;
            System.out.println("ok    " + name);
        } catch (Throwable t) {
            failed++;
            System.out.println("FAIL  " + name);
            t.printStackTrace(System.out);
        }
    }
}
