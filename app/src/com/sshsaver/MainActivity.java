package com.sshsaver;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.DateUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.webkit.MimeTypeMap;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/**
 * Machine setup + quick-send home screen.
 *
 * Screen state is static so that it outlives rotation and background work never holds on to an activity.
 * All of it is touched only on the main thread.
 */
public class MainActivity extends Ui {
    private static final int PICK = 7, PICK_KEY = 8;
    private static final int RECENT = 5;
    private static final int MAX_KEY = 64 * 1024;
    /** URI because keyboards autocorrect paths and names ("usr" to "use") with NO_SUGGESTIONS alone. */
    private static final int PLAIN = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** What is typed on the setup screen. */
    private static class Form {
        String host = "", port = "22", user = "", password = "", passphrase = "", folder = "";
        byte[] key;
        String keyName, error;
        boolean useKey;
        boolean editing;      // a machine is already stored
        boolean folderOnly;   // ask only for the folder
        boolean changeFolder; // folderOnly, opened from the menu
        String pin;           // host key seen just before the folder question
        boolean connecting;
        boolean saving;       // connected, too late to cancel
        int run;              // bumped to ignore a cancelled attempt
    }

    /** The stored machine without its secrets. */
    private static class Machine { String host, user, folder, fingerprint; int port; boolean useKey; }

    private static class UserError extends Exception { UserError(String m) { super(m); } }

    private static MainActivity live;
    private static int version;      // bumped on every state change
    private static Form form;        // null: home
    private static Machine machine;  // null: not configured, or not loaded yet
    private static boolean machineLoading;
    private static int gen;          // bumped when the machine changes, so stale results are dropped
    private static int loadingGen = -1;
    private static boolean loadAgain;
    private static List<Ssh.Entry> recent;
    private static String recentError;

    /** The files behind two of the quick-send cards. Found in the background: folders can be large. */
    private static class PhoneFiles { File download, shot; Bitmap thumb; long shotTime; }
    private static PhoneFiles phone; // null: not looked up yet
    private static boolean phoneLoading;

    private int shown = -1;          // the version this activity has rendered
    private LinearLayout recentBox, phoneBox;

    private final BroadcastReceiver changed = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { loadRecent(true); }
    };

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        live = this;
        if (form == null && b != null) restoreForm(b);
        if (b == null && Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
    }

    @Override
    protected void onStart() {
        super.onStart();
        IntentFilter f = new IntentFilter(UploadService.ACTION_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(changed, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(changed, f);
        loadRecent(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        live = this;
        if (form == null || shown != version) render();
    }

    @Override protected void onStop() { unregisterReceiver(changed); super.onStop(); }

    @Override
    protected void onDestroy() {
        if (live == this) {
            live = null;
            if (isFinishing() && form != null && !form.connecting) { form = null; version++; } // forget typed secrets
        }
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus && form == null) render(); // clipboard is only readable while focused
    }

    @Override public void onBackPressed() { if (!cancel()) super.onBackPressed(); }

    /** For process death only (e.g. while the key picker is open): everything but the secrets. */
    @Override
    protected void onSaveInstanceState(Bundle b) {
        super.onSaveInstanceState(b);
        Form f = form;
        if (f == null) return;
        b.putStringArray("form", new String[]{f.host, f.port, f.user, f.folder});
        b.putBooleanArray("flags", new boolean[]{f.useKey, f.editing, f.changeFolder});
    }

    private void restoreForm(Bundle b) {
        String[] s = b.getStringArray("form");
        boolean[] x = b.getBooleanArray("flags");
        if (s == null || x == null || x[1] != Config.isConfigured(this)) return;
        Form f = new Form();
        f.host = s[0]; f.port = s[1]; f.user = s[2]; f.folder = s[3];
        f.useKey = x[0]; f.editing = x[1]; f.changeFolder = f.folderOnly = x[2];
        form = f;
    }

    private static void update() {
        version++;
        if (live != null) live.render();
    }

    /** Decrypting blocks, so the stored machine arrives a moment later. */
    private static void loadMachine(Context app) {
        if (machineLoading) return;
        machineLoading = true;
        new Thread(() -> {
            Config c = Config.load(app);
            Machine m = c == null ? null : new Machine();
            if (m != null) {
                m.host = c.host; m.port = c.port; m.user = c.user; m.folder = c.folder;
                m.fingerprint = c.fingerprint; m.useKey = c.privateKey != null;
            }
            MAIN.post(() -> {
                machineLoading = false;
                machine = m;
                if (m == null) {
                    form = new Form();
                    form.error = "Can't read the stored login, set up again";
                }
                update();
            });
        }, "load-machine").start();
    }

    private void render() {
        shown = version;
        root.removeAllViews();
        recentBox = phoneBox = null;
        // An unreadable machine is set up from scratch: then there is a form that isn't editing.
        if (machine == null && (form == null || form.editing)) {
            if (Config.isConfigured(this)) {
                header("SSH Saver", "");
                loadMachine(getApplicationContext());
                return;
            }
            form = new Form();
        }
        if (form != null) setup(form); else home();
    }

    // ---------------------------------------------------------------- setup

    private void setup(Form f) {
        if (f.folderOnly) header("Folder", f.user + "@" + f.host);
        else if (f.editing) header("Edit machine", machine.user + "@" + machine.host);
        else header("SSH Saver", "Connect your machine");

        if (!f.folderOnly) {
            EditText[] secret = new EditText[1];
            TextView[] keyBox = new TextView[1];
            Runnable hints = () -> {
                String kept = keepsSecret(f) ? " (unchanged)" : "";
                if (f.useKey) {
                    keyBox[0].setText(f.key != null ? f.keyName : "Private key file" + kept);
                    keyBox[0].setTextColor(f.key != null ? ink : grey);
                    secret[0].setHint("Passphrase" + (f.key == null && !kept.isEmpty() ? kept : " (optional)"));
                } else secret[0].setHint("Password" + kept);
            };
            int hidden = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
            EditText host = field("Host", f.host, PLAIN, s -> { f.host = s; hints.run(); });
            field("Port", f.port, InputType.TYPE_CLASS_NUMBER, s -> { f.port = s; hints.run(); });
            field("User", f.user, PLAIN, s -> { f.user = s; hints.run(); });
            if (f.useKey) {
                TextView k = tv("", 20, ink, false);
                k.setPadding(dp(16), dp(14), dp(16), dp(14));
                k.setBackground(box(paper, ink, dp(10)));
                k.setSingleLine(true);
                k.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                if (!f.connecting) k.setOnClickListener(v -> pick(PICK_KEY, false));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                lp.bottomMargin = dp(14);
                root.addView(k, lp);
                keyBox[0] = k;
                secret[0] = field("", f.passphrase, hidden, s -> f.passphrase = s);
            } else secret[0] = field("", f.password, hidden, s -> f.password = s);
            hints.run();
            if (!f.connecting) {
                TextView t = link(f.useKey ? "Use a password" : "Use a private key file", v -> { f.useKey = !f.useKey; update(); });
                t.setPadding(0, 0, 0, dp(16));
            }
            if (!f.connecting) host.requestFocus();
        }
        EditText folder = field("Folder (default: Downloads)", f.folder, PLAIN, s -> f.folder = s);
        if (f.folderOnly && !f.connecting) folder.requestFocus();

        if (f.error != null) {
            TextView e = tv(f.error, 16, ink, true);
            e.setPadding(0, 0, 0, dp(8));
            root.addView(e);
        }
        if (f.connecting) primary("Connecting…", null);
        else primary(f.changeFolder ? "Save" : "Connect", v -> connect(f));
        if (f.connecting || f.editing || f.folderOnly) link("Cancel", v -> cancel());
    }

    /** One step back. False when there is nothing to go back from. */
    private boolean cancel() {
        Form f = form;
        if (f == null) return false;
        if (f.saving) return true;
        if (f.connecting) { f.run++; f.connecting = false; }
        else if (f.folderOnly && !f.changeFolder) { f.folderOnly = false; f.pin = null; f.error = null; }
        else if (f.editing) form = null;
        else return false;
        update();
        loadRecent(false); // uploads may have finished meanwhile
        return true;
    }

    private void edit(boolean folderOnly) {
        Form f = new Form();
        f.host = machine.host; f.port = String.valueOf(machine.port); f.user = machine.user;
        f.folder = machine.folder; f.useKey = machine.useKey;
        f.editing = true;
        f.folderOnly = f.changeFolder = folderOnly;
        form = f;
        update();
    }

    private static int port(String s) {
        try {
            int p = s.trim().isEmpty() ? 22 : Integer.parseInt(s.trim());
            return p > 0 && p < 65536 ? p : -1;
        } catch (NumberFormatException e) { return -1; }
    }

    /** The rule for stored secrets: they go only to the host, port and user they were entered for. */
    private static boolean sameLogin(String host, int port, String user, String host2, int port2, String user2) {
        return host.equalsIgnoreCase(host2) && port == port2 && user.equals(user2);
    }

    /** A blank secret may stand for the stored one only if it would go to the same machine and user. */
    private static boolean keepsSecret(Form f) {
        Machine m = machine;
        return f.editing && m != null && f.useKey == m.useKey
                && sameLogin(Ssh.cleanHost(f.host), port(f.port), f.user.trim(), m.host, m.port, m.user);
    }

    private void connect(Form f) {
        if (f.connecting) return;
        boolean blank = f.useKey ? f.key == null : f.password.isEmpty();
        f.error = Ssh.cleanHost(f.host).isEmpty() ? "Enter the host"
                : port(f.port) < 0 ? "Port must be 1 to 65535"
                : f.user.trim().isEmpty() ? "Enter the user"
                : blank && !keepsSecret(f) ? (f.useKey ? "Choose the private key file" : "Enter the password") : null;
        if (f.error != null) { update(); return; }

        Config d = new Config();
        d.host = Ssh.cleanHost(f.host); d.port = port(f.port); d.user = f.user.trim();
        d.folder = f.folder; // blank: Downloads
        d.hostKey = f.pin;
        if (f.useKey) {
            d.privateKey = f.key;
            d.passphrase = f.passphrase.isEmpty() ? null : f.passphrase;
        } else d.password = blank ? null : f.password;

        boolean editing = f.editing;
        int run = ++f.run;
        f.connecting = true;
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(root.getWindowToken(), 0);
        update();
        Context app = getApplicationContext();
        new Thread(() -> {
            Config r = null;
            Throwable err = null;
            try {
                if (editing) fillFromStored(Config.load(app), d, blank);
                r = Ssh.setup(d);
            } catch (Throwable t) { err = t; }
            Config result = r;
            Throwable e = err;
            MAIN.post(() -> connected(app, f, run, d, result, e));
        }, "ssh-setup").start();
    }

    private static void fillFromStored(Config s, Config d, boolean blank) throws UserError {
        if (s == null) throw new UserError("Can't read the stored machine");
        boolean sameHost = d.host.equalsIgnoreCase(s.host) && d.port == s.port;
        if (sameHost && d.hostKey == null) d.hostKey = s.hostKey; // stays pinned
        if (!blank) return;
        if (!sameLogin(d.host, d.port, d.user, s.host, s.port, s.user)) throw new UserError("Enter the password or key");
        d.password = s.password;
        d.privateKey = s.privateKey;
        if (d.passphrase == null) d.passphrase = s.passphrase;
    }

    private static void connected(Context app, Form f, int run, Config draft, Config result, Throwable err) {
        if (form != f || f.run != run) return; // cancelled
        if (err == null && !f.saving) {
            f.saving = true;
            new Thread(() -> {
                Throwable failed = null;
                try { result.save(app); } catch (Throwable t) { failed = t; }
                Throwable e = failed;
                MAIN.post(() -> connected(app, f, run, draft, result, e));
            }, "save-machine").start();
            return;
        }
        f.connecting = f.saving = false;
        if (err == null) {
            form = null;
            machineChanged();
        } else if (err instanceof Ssh.NoFolderException) {
            f.folderOnly = true;
            f.pin = draft.hostKey;
            f.error = "No Downloads folder on this machine";
        } else {
            f.error = err instanceof UserError ? err.getMessage() : Ssh.message(err);
        }
        if (live == null && form != null) form = null; // nobody left to retry: forget the secrets
        update();
    }

    private static void machineChanged() {
        machine = null;
        gen++;
        loadAgain = false;
        recent = null;
        recentError = null;
    }

    private void readKey(Uri u) {
        Form f = form;
        if (f == null) return;
        Context app = getApplicationContext();
        new Thread(() -> {
            byte[] key = null;
            String name = "Private key", err = null;
            try (InputStream in = app.getContentResolver().openInputStream(u)) {
                if (in == null) throw new IOException("no stream");
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                byte[] b = new byte[8192];
                for (int n; (n = in.read(b)) > 0; ) {
                    o.write(b, 0, n);
                    if (o.size() > MAX_KEY) throw new UserError("That is not a private key file");
                }
                if (o.size() == 0) throw new UserError("That file is empty");
                key = o.toByteArray();
                try (Cursor c = app.getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                    if (c != null && c.moveToFirst() && c.getString(0) != null) name = c.getString(0);
                } catch (RuntimeException ignored) { } // the name is only for display
            } catch (UserError e) { err = e.getMessage(); }
            catch (Exception e) { err = "Can't read that file"; }
            byte[] k = key;
            String n = name, e = err;
            MAIN.post(() -> {
                if (form != f || f.connecting) return;
                if (k != null) { f.key = k; f.keyName = n; }
                f.error = e;
                update();
            });
        }, "read-key").start();
    }

    // ---------------------------------------------------------------- home

    private void home() {
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(0, 0, 0, dp(20));
        top.addView(tv("SSH Saver", 32, ink, true), new LinearLayout.LayoutParams(0, -2, 1));
        TextView more = tv("⋮", 30, ink, true);
        more.setGravity(Gravity.CENTER);
        more.setContentDescription("Menu");
        more.setOnClickListener(this::showMenu);
        top.addView(more, new LinearLayout.LayoutParams(dp(56), dp(56)));
        root.addView(top);

        primary("Browse files & send", v -> pick(PICK, true));

        TextView quick = sectionView("Quick send");
        root.addView(quick);
        CharSequence clip = clipboardPreview();
        card(root, "Clipboard", clip == null ? "Empty" : clip, null, clip == null ? null : v -> sendClipboard());

        if (!hasFilesAccess()) {
            card(root, "Last download & screenshot", "Tap to allow file access (one time)", null, v -> askFilesAccess());
        } else {
            phoneBox = new LinearLayout(this);
            phoneBox.setOrientation(LinearLayout.VERTICAL);
            root.addView(phoneBox);
            showPhoneFiles();
            loadPhoneFiles();
        }

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, dp(28), 0, dp(10));
        TextView title = sectionView("Recent in " + folderName(machine.folder));
        title.setPadding(0, 0, dp(10), 0);
        head.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        TextView refresh = tv("↻ Refresh", 15, ink, true);
        refresh.setPadding(dp(14), dp(8), dp(14), dp(8));
        refresh.setBackground(box(paper, line, dp(18)));
        refresh.setOnClickListener(v -> refresh());
        head.addView(refresh);
        root.addView(head);
        recentBox = new LinearLayout(this);
        recentBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(recentBox);
        showRecent();
        if (recent == null && recentError == null) loadRecent(false);
    }

    private static String folderName(String path) {
        String n = path == null ? "" : new File(path).getName();
        return n.isEmpty() ? "/" : n;
    }

    private void refresh() {
        recent = null;
        recentError = null;
        render();
    }

    private void showMenu(View anchor) {
        Machine m = machine;
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(m.user + "@" + m.host + "  ·  " + m.folder).setEnabled(false);
        pm.getMenu().add(0, 1, 0, "Host key fingerprint");
        pm.getMenu().add(0, 2, 0, "Refresh");
        pm.getMenu().add(0, 3, 0, "Change folder");
        pm.getMenu().add(0, 4, 0, "Edit machine");
        pm.getMenu().add(0, 5, 0, "Remove machine");
        pm.getMenu().add(0, 6, 0, "About");
        pm.setOnMenuItemClickListener(i -> {
            switch (i.getItemId()) {
                case 1: new AlertDialog.Builder(this).setTitle("Host key").setMessage(m.fingerprint)
                        .setPositiveButton("OK", null).show(); break;
                case 2: refresh(); break;
                case 3: edit(true); break;
                case 4: edit(false); break;
                case 5: confirmRemove(); break;
                case 6: startActivity(new Intent(this, About.class)); break;
                default: return false;
            }
            return true;
        });
        pm.show();
    }

    private void confirmRemove() {
        new AlertDialog.Builder(this).setMessage("Remove " + machine.user + "@" + machine.host + " from SSH Saver?")
                .setPositiveButton("Remove", (d, w) -> {
                    Config.clear(getApplicationContext());
                    form = null;
                    machineChanged();
                    update();
                })
                .setNegativeButton("Cancel", null).show();
    }

    // ---------------------------------------------------------------- actions

    private CharSequence clipboardPreview() {
        ClipData c = getSystemService(ClipboardManager.class).getPrimaryClip();
        if (c == null || c.getItemCount() == 0) return null;
        ClipData.Item it = c.getItemAt(0);
        if (it.getUri() != null) return "File: " + it.getUri().getLastPathSegment();
        CharSequence t = it.coerceToText(this);
        return TextUtils.isEmpty(t) ? null : t;
    }

    private void sendClipboard() {
        ClipData c = getSystemService(ClipboardManager.class).getPrimaryClip();
        if (c == null || c.getItemCount() == 0) { toast("Clipboard is empty"); return; }
        ClipData.Item it = c.getItemAt(0);
        if (it.getUri() != null) { sendFiles(it.getUri()); return; }
        UploadService.start(this, new Intent(this, UploadService.class).putExtra("text", it.coerceToText(this).toString()));
        toast("Saving clipboard…");
    }

    private void sendFiles(Uri... uris) {
        int skipped = UploadService.start(this, new Intent(this, UploadService.class), Arrays.asList(uris));
        toast(skipped > 0 ? "Can't read " + skipped + " of the files" : uris.length == 1 ? "Saving…" : "Saving " + uris.length + " files…");
    }

    private void pick(int req, boolean multiple) {
        try {
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple), req);
        } catch (ActivityNotFoundException e) { toast("No file picker found"); }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (res != RESULT_OK || data == null) return;
        if (req == PICK_KEY) {
            if (data.getData() != null) readKey(data.getData());
            return;
        }
        if (req != PICK) return;
        ClipData c = data.getClipData();
        if (c != null && c.getItemCount() > 0) {
            Uri[] us = new Uri[c.getItemCount()];
            for (int i = 0; i < us.length; i++) us[i] = c.getItemAt(i).getUri();
            sendFiles(us);
        } else if (data.getData() != null) sendFiles(data.getData());
    }

    // ---------------------------------------------------------------- recent files

    /** force: files changed, so reload even if a load is already running. */
    private void loadRecent(boolean force) {
        if (form != null || machine == null || !Config.isConfigured(this)) return;
        if (loadingGen != gen) load(getApplicationContext());
        else if (force) loadAgain = true;
    }

    private static void load(Context app) {
        int g = gen;
        loadingGen = g;
        new Thread(() -> {
            List<Ssh.Entry> r = null;
            String err = null;
            try {
                Config c = Config.load(app);
                if (c == null) throw new UserError("Can't read the stored machine");
                try (Ssh s = Ssh.open(c)) { r = s.recent(RECENT); }
            } catch (UserError e) { err = e.getMessage(); }
            catch (Throwable t) { if (r == null) err = Ssh.message(t); } // failing to close is fine
            List<Ssh.Entry> list = r;
            String e = err;
            MAIN.post(() -> {
                if (g != gen) return; // another machine by now
                loadingGen = -1;
                if (list != null) recent = list;
                recentError = e;
                if (live != null) live.showRecent();
                if (loadAgain) { loadAgain = false; load(app); }
            });
        }, "ssh-recent").start();
    }

    private void showRecent() {
        if (recentBox == null) return;
        recentBox.removeAllViews();
        if (recentError != null) recentBox.addView(tv(recentError, 15, grey, false));
        if (recent == null) {
            if (recentError == null) recentBox.addView(tv("Loading…", 15, grey, false));
        } else if (recent.isEmpty()) {
            if (recentError == null) recentBox.addView(tv("No files yet", 15, grey, false));
        } else for (Ssh.Entry e : recent) recentBox.addView(fileRow(e));
    }

    private static String kind(String name) {
        int dot = name.lastIndexOf('.');
        String mime = dot < 0 ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT));
        if (mime == null) return "File";
        return mime.startsWith("image/") ? "Photo" : mime.startsWith("video/") ? "Video"
                : mime.startsWith("audio/") ? "Audio" : mime.startsWith("text/") ? "Text" : "File";
    }

    private View fileRow(Ssh.Entry e) {
        String kind = kind(e.name);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(10));
        TextView icon = tv(kind.substring(0, 1), 18, ink, true);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(box(paper, line, dp(8)));
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(48), dp(48));
        ip.rightMargin = dp(14);
        row.addView(icon, ip);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView t1 = tv(e.name, 16, ink, false);
        t1.setMaxLines(2);
        t1.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(t1);
        long when = Math.min(e.mtimeMs, System.currentTimeMillis()); // the machine's clock may be ahead
        col.addView(tv(kind + " · " + Formatter.formatShortFileSize(this, e.size) + " · "
                + DateUtils.getRelativeTimeSpanString(when), 13, grey, false));
        row.addView(col, new LinearLayout.LayoutParams(0, -2, 1));

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.addView(row);
        View sep = new View(this);
        sep.setBackgroundColor(line);
        wrap.addView(sep, new LinearLayout.LayoutParams(-1, 1));
        return wrap;
    }

    // ---------------------------------------------------------------- phone files

    private boolean hasFilesAccess() {
        return Build.VERSION.SDK_INT >= 30 ? Environment.isExternalStorageManager()
                : checkSelfPermission("android.permission.READ_EXTERNAL_STORAGE") == PackageManager.PERMISSION_GRANTED;
    }

    private void askFilesAccess() {
        if (Build.VERSION.SDK_INT < 30) {
            requestPermissions(new String[]{"android.permission.READ_EXTERNAL_STORAGE"}, 2);
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException e) {
            try { startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)); }
            catch (ActivityNotFoundException e2) { toast("Allow file access in system settings"); }
        }
    }

    private static File publicDir(String type) { return Environment.getExternalStoragePublicDirectory(type); }

    private static void loadPhoneFiles() {
        if (phoneLoading) return;
        phoneLoading = true;
        PhoneFiles old = phone;
        new Thread(() -> {
            PhoneFiles p = new PhoneFiles();
            p.download = newest(publicDir(Environment.DIRECTORY_DOWNLOADS));
            p.shot = newest(new File(publicDir(Environment.DIRECTORY_PICTURES), "Screenshots"),
                    new File(publicDir(Environment.DIRECTORY_DCIM), "Screenshots"));
            if (p.shot != null) {
                p.shotTime = p.shot.lastModified();
                p.thumb = old != null && p.shot.equals(old.shot) && p.shotTime == old.shotTime ? old.thumb : thumb(p.shot);
            }
            MAIN.post(() -> {
                phoneLoading = false;
                phone = p;
                if (live != null) live.showPhoneFiles();
            });
        }, "phone-files").start();
    }

    private void showPhoneFiles() {
        if (phoneBox == null) return;
        phoneBox.removeAllViews();
        PhoneFiles p = phone == null ? new PhoneFiles() : phone;
        String none = phone == null ? "Loading…" : "Nothing here";
        card(phoneBox, "Last download", p.download == null ? none : describe(p.download), null,
                p.download == null ? null : v -> sendFiles(Uri.fromFile(p.download)));
        card(phoneBox, "Last screenshot", p.shot == null ? none : describe(p.shot), p.thumb,
                p.shot == null ? null : v -> sendFiles(Uri.fromFile(p.shot)));
    }

    /** Newest regular, non-hidden file across the given folders. */
    private static File newest(File... dirs) {
        File best = null;
        for (File d : dirs) {
            File[] fs = d.listFiles();
            if (fs == null) continue;
            for (File f : fs)
                if (f.isFile() && !f.getName().startsWith(".") && (best == null || f.lastModified() > best.lastModified())) best = f;
        }
        return best;
    }

    private CharSequence describe(File f) {
        return f.getName() + "\n" + Formatter.formatShortFileSize(this, f.length()) + " · "
                + DateUtils.getRelativeTimeSpanString(f.lastModified());
    }

    private static Bitmap thumb(File f) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = 8;
        return BitmapFactory.decodeFile(f.getAbsolutePath(), o);
    }

    // ---------------------------------------------------------------- views

    private void header(String title, String sub) {
        root.addView(tv(title, 32, ink, true));
        TextView s = tv(sub, 17, grey, false);
        s.setPadding(0, dp(4), 0, dp(24));
        root.addView(s);
    }

    private TextView sectionView(String t) {
        TextView v = tv(t.toUpperCase(), 14, grey, true);
        v.setLetterSpacing(0.1f);
        v.setPadding(0, dp(28), 0, dp(10));
        return v;
    }

    private EditText field(String hint, String value, int type, Consumer<String> onChange) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setInputType(type);
        e.setSingleLine(true);
        e.setTextSize(20);
        e.setTextColor(ink);
        e.setHintTextColor(grey);
        e.setPadding(dp(16), dp(14), dp(16), dp(14));
        e.setBackground(box(paper, ink, dp(10)));
        e.setText(value);
        e.setSelection(e.length());
        e.setEnabled(!form.connecting);
        e.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) { onChange.accept(s.toString()); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(14);
        root.addView(e, lp);
        return e;
    }

    private void card(LinearLayout parent, String title, CharSequence sub, Bitmap img, View.OnClickListener l) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.HORIZONTAL);
        c.setGravity(Gravity.CENTER_VERTICAL);
        c.setPadding(dp(18), dp(16), dp(18), dp(16));
        c.setBackground(box(paper, l == null ? line : ink, dp(14)));
        c.setMinimumHeight(dp(84));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.addView(tv(title, 19, l == null ? grey : ink, true));
        TextView s = tv(sub, 15, grey, false);
        s.setMaxLines(2);
        s.setEllipsize(TextUtils.TruncateAt.END);
        s.setPadding(0, dp(4), 0, 0);
        col.addView(s);
        c.addView(col, new LinearLayout.LayoutParams(0, -2, 1));

        if (img != null) {
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(img);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackground(box(paper, line, dp(6)));
            iv.setClipToOutline(true);
            LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(64), dp(84));
            ip.leftMargin = dp(12);
            c.addView(iv, ip);
        }
        if (l != null) {
            TextView arrow = tv("Send ›", 17, ink, true);
            arrow.setPadding(dp(14), 0, 0, 0);
            c.addView(arrow);
            c.setOnClickListener(l);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(12);
        parent.addView(c, lp);
    }
}
