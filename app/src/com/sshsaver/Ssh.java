package com.sshsaver;

import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.HostKeyRepository;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.JSchAlgoNegoFailException;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.JSchHostKeyException;
import com.jcraft.jsch.KeyPair;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpException;
import com.jcraft.jsch.SftpProgressMonitor;
import com.jcraft.jsch.UserInfo;

import java.io.Closeable;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One SFTP connection to the configured machine. Everything here blocks, and an instance is for one thread at a time.
 * No Android imports: test/run.sh runs this class on a plain JVM.
 */
class Ssh implements Closeable {
    private static final int CONNECT_TIMEOUT_MS = 20_000;
    /** A dead connection is noticed after about KEEPALIVE_MS * (KEEPALIVE_MAX + 1). */
    private static final int KEEPALIVE_MS = 15_000, KEEPALIVE_MAX = 3;
    private static final int MAX_NAME_BYTES = 200; // most filesystems allow 255; leave room for " (1)"

    static {
        // JSch picks its ed25519/x25519 classes by Java version, through multi-release jar entries that d8 drops.
        // Name the BouncyCastle ones, so that Android and the JVM tests run the same code.
        JSch.setConfig("xdh", "com.jcraft.jsch.bc.XDH");
        JSch.setConfig("ssh-ed25519", "com.jcraft.jsch.bc.SignatureEd25519");
        JSch.setConfig("ssh-ed448", "com.jcraft.jsch.bc.SignatureEd448");
        JSch.setConfig("keypairgen.eddsa", "com.jcraft.jsch.bc.KeyPairGenEdDSA");
        JSch.setConfig("mlkem768", "com.jcraft.jsch.bc.MLKEM768");
        JSch.setConfig("mlkem1024", "com.jcraft.jsch.bc.MLKEM1024");
    }

    interface Progress { void onProgress(long sent); }

    static class Entry { String name; long size; long mtimeMs; }

    /** No folder was given and the machine has no Downloads folder: ask the user for one. */
    static class NoFolderException extends Exception {
        NoFolderException() { super("No Downloads folder on the machine"); }
    }

    /** The stream to upload can't be read, as opposed to a problem with the machine. */
    static class ReadException extends Exception {
        ReadException(Throwable cause) { super(cause); }
    }

    /** A failure whose message is already fit for the user. */
    private static class SshException extends IOException {
        SshException(String message) { super(message); }
        SshException(String message, Throwable cause) { super(message, cause); }
    }

    /** .part files left behind when a connection dropped, as machine + path. The next open() removes them. */
    private static final Set<String> orphans = ConcurrentHashMap.newKeySet();

    private final Session session;
    private final String machine;
    private final HostKeys hostKeys;
    private ChannelSftp sftp;
    private String folder;

    /**
     * Connects, pins the host key and resolves the folder. Returns a completed copy of the draft, not saved.
     * A host key already in the draft is enforced; leave it null to trust the machine on first contact. If the caller
     * has to ask for a folder and try again (NoFolderException), the draft has the key by then, so it stays pinned.
     */
    static Config setup(Config draft) throws Exception {
        Config c = new Config();
        c.host = cleanHost(draft.host);
        c.port = draft.port;
        c.user = draft.user.trim();
        c.password = draft.password;
        c.privateKey = draft.privateKey;
        c.passphrase = draft.passphrase;
        c.hostKey = draft.hostKey;
        try (Ssh ssh = new Ssh(c)) {
            c.hostKey = ssh.hostKeys.pinned;
            c.fingerprint = ssh.hostKeys.fingerprint;
            try {
                c.folder = ssh.resolveFolder(draft.folder);
            } catch (NoFolderException e) {
                draft.hostKey = c.hostKey;
                throw e;
            }
        }
        return c;
    }

    /** The form a host is stored in: "[::1]" is "::1". */
    static String cleanHost(String s) {
        s = s.trim();
        return s.startsWith("[") && s.endsWith("]") ? s.substring(1, s.length() - 1) : s;
    }

    static Ssh open(Config c) throws Exception {
        if (c.hostKey == null || c.folder == null) throw new SshException("Not set up yet");
        Ssh ssh = new Ssh(c);
        ssh.folder = c.folder;
        ssh.removeOrphans();
        return ssh;
    }

    private Ssh(Config c) throws Exception {
        JSch jsch = new JSch();
        String auth = null;
        if (c.privateKey != null) {
            addKey(jsch, c.privateKey, c.passphrase);
            auth = "publickey";
        }
        if (c.password != null) auth = (auth == null ? "" : auth + ",") + "password,keyboard-interactive";
        if (auth == null) throw new SshException("No password or private key given");

        machine = c.user + "@" + c.host + ":" + c.port + "\0";
        hostKeys = new HostKeys(c.hostKey);
        session = jsch.getSession(c.user, c.host, c.port);
        session.setHostKeyRepository(hostKeys);
        session.setConfig("StrictHostKeyChecking", "yes");
        session.setConfig("server_host_key", hostKeys.algorithms());
        session.setConfig("PreferredAuthentications", auth);
        if (c.password != null) session.setPassword(c.password.getBytes(StandardCharsets.UTF_8));
        session.setServerAliveInterval(KEEPALIVE_MS);
        session.setServerAliveCountMax(KEEPALIVE_MAX);
        session.setDaemonThread(true);
        try {
            session.connect(CONNECT_TIMEOUT_MS);
            openChannel();
        } catch (Exception e) {
            close();
            // We only offer the pinned key's type, so a machine that has no such key any more ends up here too.
            boolean changed = e instanceof JSchHostKeyException || (c.hostKey != null
                    && e instanceof JSchAlgoNegoFailException
                    && "server_host_key".equals(((JSchAlgoNegoFailException) e).getAlgorithmName()));
            if (changed) throw new SshException("The machine's host key has changed. If you expected this, set it up again", e);
            throw e;
        }
    }

    private static void addKey(JSch jsch, byte[] key, String passphrase) throws SshException {
        // Causes are left out: parser errors may quote what they were parsing.
        if (new String(key, StandardCharsets.ISO_8859_1).matches("(?s)\\s*(ssh-|ecdsa-|sk-).*"))
            throw new SshException("That is a public key. Pick the private key file");
        KeyPair pair;
        try {
            pair = KeyPair.load(jsch, key.clone(), null);
        } catch (Exception e) {
            throw new SshException("Not a usable private key file");
        }
        byte[] pass = passphrase == null || passphrase.isEmpty() ? null : passphrase.getBytes(StandardCharsets.UTF_8);
        try {
            if (pair.isEncrypted()) {
                if (pass == null) throw new SshException("The private key needs a passphrase");
            }
            jsch.addIdentity("key", key.clone(), null, pass);
        } catch (JSchException e) {
            throw new SshException(pair.isEncrypted() ? "Wrong passphrase for the private key" : "Not a usable private key file");
        } finally {
            pair.dispose();
        }
    }

    private void openChannel() throws JSchException {
        sftp = (ChannelSftp) session.openChannel("sftp");
        sftp.connect(CONNECT_TIMEOUT_MS);
    }

    @Override public void close() {
        if (sftp != null) sftp.disconnect();
        session.disconnect();
    }

    /**
     * Uploads without ever overwriting, and returns the name the file got. Does not close the stream.
     * The size is only a hint from the sharing app: what counts is the end of the stream.
     */
    String upload(InputStream in, String name, long size, Progress p) throws Exception {
        name = cleanName(name);
        String part = path(".sshsaver-" + UUID.randomUUID() + ".part");
        boolean done = false;
        try {
            Source src = new Source(in);
            long[] sent = {0};
            try { sftp.put(src, quote(part), new SftpProgressMonitor() {
                @Override public void init(int op, String from, String to, long max) {}
                @Override public void end() {}
                @Override public boolean count(long n) {
                    sent[0] += n;
                    if (p != null) p.onProgress(sent[0]);
                    return true;
                }
            }); } catch (Exception e) { if (src.error == null) throw e; }
            if (src.error != null) throw new ReadException(src.error);
            if (sftp.lstat(quote(part)).getSize() != sent[0]) throw new SshException("The upload was cut short");

            String result = name;
            for (int i = 1; !claim(part, path(result)); i++) result = numbered(name, i);
            done = true;
            return result;
        } finally {
            if (!done) discard(part);
        }
    }

    /** Moves the finished .part to its final name. False if that name is taken. */
    private boolean claim(String part, String target) throws SftpException {
        if (exists(target)) return false;
        try {
            sftp.hardlink(quote(part), quote(target)); // atomic: fails if the target has appeared meanwhile
        } catch (SftpException e) {
            if (exists(target)) return false;
            sftp.rename(quote(part), quote(target)); // no hard links there (exFAT, Android, other servers)
            return true;
        }
        try { sftp.rm(quote(part)); } catch (SftpException ignored) {} // the file is in place, which is what counts
        return true;
    }

    /** If the connection is gone, the next one has to do it. */
    private void discard(String part) {
        try {
            // A failed put can leave unread replies in the channel, so use a fresh one from here on.
            sftp.disconnect();
            openChannel();
            remove(part);
        } catch (Exception e) { orphans.add(machine + part); }
    }

    private void removeOrphans() {
        for (String o : orphans) {
            if (!o.startsWith(machine)) continue;
            try {
                remove(o.substring(machine.length()));
                orphans.remove(o);
            } catch (SftpException ignored) {} // try again next time
        }
    }

    private void remove(String path) throws SftpException {
        try { sftp.rm(quote(path)); }
        catch (SftpException e) { if (e.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) throw e; }
    }

    /** Asks the machine something that doesn't depend on the folder. */
    boolean isAlive() {
        try { sftp.realpath("."); return true; } catch (SftpException e) { return false; }
    }

    /** Newest first. */
    List<Entry> recent(int max) throws Exception {
        List<Entry> found = new ArrayList<>();
        sftp.ls(quote(folder), e -> {
            if (e.getAttrs().isReg() && !e.getFilename().startsWith(".")) {
                Entry entry = new Entry();
                entry.name = e.getFilename();
                entry.size = e.getAttrs().getSize();
                entry.mtimeMs = (e.getAttrs().getMTime() & 0xffffffffL) * 1000;
                found.add(entry);
            }
            return ChannelSftp.LsEntrySelector.CONTINUE;
        });
        Collections.sort(found, (a, b) -> Long.compare(b.mtimeMs, a.mtimeMs));
        return new ArrayList<>(found.subList(0, Math.min(Math.max(max, 0), found.size())));
    }

    private String resolveFolder(String wanted) throws Exception {
        String home = sftp.getHome();
        String dir = wanted == null ? "" : wanted.trim();
        if (dir.isEmpty()) {
            for (String d : new String[]{"Downloads", "downloads", "Download"})
                if (isDir(join(home, d))) return sftp.realpath(join(home, d));
            throw new NoFolderException();
        }
        if (dir.equals("~")) dir = home;
        else if (dir.startsWith("~/")) dir = join(home, dir.substring(2));
        else if (!dir.startsWith("/")) dir = join(home, dir);
        makeDirs(dir);
        return sftp.realpath(dir);
    }

    private void makeDirs(String dir) throws Exception {
        while (dir.length() > 1 && dir.endsWith("/")) dir = dir.substring(0, dir.length() - 1);
        if (isDir(dir)) return;
        if (exists(dir)) throw new SshException("Not a folder: " + dir);
        int slash = dir.lastIndexOf('/');
        if (slash > 0) makeDirs(dir.substring(0, slash));
        try {
            sftp.mkdir(dir); // unlike the other calls, JSch takes this path (and realpath's) unquoted
        } catch (SftpException e) {
            if (!isDir(dir)) throw e;
        }
    }

    private boolean isDir(String path) throws SftpException {
        try {
            return sftp.stat(quote(path)).isDir();
        } catch (SftpException e) {
            if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) return false;
            throw e;
        }
    }

    /** True for dangling symlinks too. */
    private boolean exists(String path) throws SftpException {
        try {
            sftp.lstat(quote(path));
            return true;
        } catch (SftpException e) {
            if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) return false;
            throw e;
        }
    }

    private String path(String name) { return join(folder, name); }

    private static String join(String dir, String name) { return dir.endsWith("/") ? dir + name : dir + "/" + name; }

    /** JSch expands * and ? in remote paths unless they are escaped. */
    private static String quote(String path) { return path.replaceAll("[\\\\*?]", "\\\\$0"); }

    /** Makes a name from another app safe as a single file name: no path separators or control characters. */
    static String cleanName(String name) {
        String s = name == null ? "" : name.replaceAll("[/\\\\\\x00-\\x1f\\x7f-\\x9f]", "_").trim();
        if (s.isEmpty() || s.equals(".") || s.equals("..")) return "file";
        int dot = extension(s);
        return cut(s.substring(0, dot), MAX_NAME_BYTES - utf8(s.substring(dot))) + s.substring(dot);
    }

    /** "a.txt" -> "a (1).txt" */
    static String numbered(String name, int i) {
        int dot = extension(name);
        return name.substring(0, dot) + " (" + i + ")" + name.substring(dot);
    }

    /** Index of the extension's dot, or the length if there is none worth keeping. */
    private static int extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 && name.length() - dot <= 20 ? dot : name.length();
    }

    private static int utf8(String s) { return s.getBytes(StandardCharsets.UTF_8).length; }

    private static String cut(String s, int maxBytes) {
        while (utf8(s) > maxBytes) s = s.substring(0, s.offsetByCodePoints(s.length(), -1));
        return s;
    }

    /** Short reason for the user. Never contains secrets. */
    static String message(Throwable t) {
        Throwable last = t;
        int depth = 0;
        for (Throwable e = t; e != null && depth++ < 10; e = e.getCause()) {
            last = e;
            if (e instanceof NoFolderException || e instanceof SshException) return e.getMessage();
            if (e instanceof UnknownHostException) return "Host not found";
            if (e instanceof NoRouteToHostException) return "No route to the machine";
            if (e instanceof SocketTimeoutException) return "Connection timed out";
            String m = String.valueOf(e.getMessage());
            if (e instanceof ConnectException) {
                if (m.contains("refused")) return "Connection refused";
                if (m.contains("unreachable")) return "Network is unreachable";
                if (m.contains("timed out")) return "Connection timed out";
                return "Can't reach the machine";
            }
            if (e instanceof JSchException) {
                if (m.startsWith("Auth ") || m.startsWith("MaxAuthTries")) return "Login failed: the machine rejected the user, password or key";
                if (m.startsWith("timeout")) return "Connection timed out";
                if (e instanceof JSchAlgoNegoFailException) return "The machine's SSH server is too old or uses unsupported encryption";
                if (m.contains("invalid server's version")) return "That port is not an SSH server";
                if (m.contains("closed by foreign host") || m.contains("session is down")) return "The machine closed the connection";
            }
            if (e instanceof SftpException) {
                int id = ((SftpException) e).id;
                if (id == ChannelSftp.SSH_FX_PERMISSION_DENIED) return "Permission denied on the machine";
                if (id == ChannelSftp.SSH_FX_NO_SUCH_FILE) return "The folder no longer exists on the machine";
            }
            if (e instanceof IOException && (m.contains("inputstream is closed") || m.contains("Pipe closed")
                    || m.contains("Broken pipe") || m.contains("Connection reset") || m.contains("channel is broken")))
                return "Connection lost";
        }
        String m = last == null ? null : last.getMessage();
        if (m == null || m.trim().isEmpty()) m = last == null ? "Unknown error" : last.getClass().getSimpleName();
        return m.length() > 200 ? m.substring(0, 200) : m;
    }

    /**
     * Turns a read error into an early end of file and keeps it for the caller. JSch then finishes the transfer in
     * an orderly way, and the error isn't mistaken for a network one.
     */
    private static class Source extends FilterInputStream {
        Exception error;

        Source(InputStream in) { super(in); }

        @Override public int read(byte[] b, int off, int len) {
            if (error != null) return -1;
            try {
                return in.read(b, off, len);
            } catch (IOException | RuntimeException e) { // content providers throw both
                error = e;
                return -1;
            }
        }
    }

    /** Accepts exactly one host key: the pinned one or, during setup, the first one seen on this connection. */
    private static class HostKeys implements HostKeyRepository {
        String pinned;
        String fingerprint;

        HostKeys(String pinned) { this.pinned = pinned; }

        /** Only the pinned key's type, so that a key type added to the machine later is no mismatch. No certificates. */
        String algorithms() {
            if (pinned == null) return "ssh-ed25519,ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521,rsa-sha2-512,rsa-sha2-256";
            String type = pinned.substring(0, Math.max(0, pinned.indexOf(' ')));
            return type.equals("ssh-rsa") ? "rsa-sha2-512,rsa-sha2-256" : type;
        }

        /** Called after the server has proved that it holds the key, before we authenticate; again on each rekey. */
        @Override public synchronized int check(String host, byte[] key) {
            try {
                HostKey k = new HostKey(host, key);
                String seen = k.getType() + " " + k.getKey();
                if (pinned == null) pinned = seen;
                if (!pinned.equals(seen)) return CHANGED;
                fingerprint = k.getFingerPrint(new JSch()).replaceAll("=+$", ""); // SHA256:..., as ssh-keygen -l prints it
                return OK;
            } catch (JSchException e) {
                return CHANGED;
            }
        }

        @Override public void add(HostKey k, UserInfo ui) {}
        @Override public void remove(String host, String type) {}
        @Override public void remove(String host, String type, byte[] key) {}
        @Override public String getKnownHostsRepositoryID() { return "pinned"; }
        @Override public HostKey[] getHostKey() { return new HostKey[0]; }
        @Override public HostKey[] getHostKey(String host, String type) { return new HostKey[0]; }
    }
}
