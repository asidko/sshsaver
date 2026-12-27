package com.sshsaver;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.provider.OpenableColumns;
import android.system.Os;
import android.text.format.Formatter;
import android.webkit.MimeTypeMap;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Streams shared content to the SSH machine. One share = one batch = one connection. */
public class UploadService extends Service {
    /** Sent inside the app after each batch, so the home screen can reload its list. */
    static final String ACTION_CHANGED = "com.sshsaver.CHANGED";
    private static final String CH = "upload";
    private static final int NOTIF_PROGRESS = 1, NOTIF_DONE = 2, NOTIF_FAILED = 3;
    private static final long WAKE_MS = 60 * 60 * 1000L;

    static void start(Context c, Intent i) { c.startForegroundService(i); }

    /**
     * Starts the upload of the URIs we may read, plus any text in the intent, and returns how many URIs were left out.
     * One URI without a read grant would make the whole start throw.
     */
    static int start(Context c, Intent i, List<Uri> uris) {
        ClipData clip = null;
        int skipped = 0;
        for (Uri u : uris) {
            try {
                c.grantUriPermission(c.getPackageName(), u, Intent.FLAG_GRANT_READ_URI_PERMISSION); // only a check: throws if we can't
            } catch (SecurityException e) { skipped++; continue; }
            if (clip == null) clip = ClipData.newRawUri("", u);
            else clip.addItem(new ClipData.Item(u));
        }
        if (clip != null) {
            i.setClipData(clip);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION); // pass our read grant on
        }
        if (clip != null || i.hasExtra("text")) start(c, i);
        return skipped;
    }

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();
    private int inFlight, savedCount, failedCount; // inFlight: shares not finished yet. Service stops at 0.
    private String lastFailure;
    private volatile String host = "SSH machine";
    private int lastStartId;
    private boolean foreground;
    private NotificationManager nm;
    private PowerManager.WakeLock wake;
    private long lastNotify;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CH, "Uploads", NotificationManager.IMPORTANCE_LOW));
        wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sshsaver:upload");
        wake.setReferenceCounted(false); // acquire() again just extends the timeout
        wake.acquire(WAKE_MS);
    }

    @Override
    public void onDestroy() {
        if (wake.isHeld()) wake.release();
        worker.shutdown();
        super.onDestroy();
    }

    // The read grant on the shared URIs belongs to this start: it ends when the service stops, so
    // checkStop() must not stop it before every accepted share has been read.
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!foreground) {
            startForeground(NOTIF_PROGRESS, progressNotif("Preparing…", 0, 0));
            foreground = true;
        }
        lastStartId = startId;
        if (intent == null) { checkStop(); return START_NOT_STICKY; }
        synchronized (lock) { inFlight++; }
        worker.execute(() -> {
            try { process(intent); }
            catch (Throwable t) { fail(1, Ssh.message(t)); }
            finally {
                sendBroadcast(new Intent(ACTION_CHANGED).setPackage(getPackageName()));
                synchronized (lock) { inFlight--; }
                // On main, like onStartCommand, so a new share can't slip in between the check and the stop.
                main.post(this::checkStop);
            }
        });
        return START_NOT_STICKY;
    }

    private void process(Intent in) throws Exception {
        List<Item> items = items(in);
        if (items.isEmpty()) return;
        Config cfg = Config.load(this);
        if (cfg == null) { fail(items.size(), "SSH Saver is not set up"); return; }
        host = cfg.host;
        updateNotif("Connecting…", 0, 0);
        try (Batch b = new Batch(cfg, items)) { b.run(); }
    }

    /** The connection and progress of one share. Worker thread only. */
    private class Batch implements AutoCloseable {
        final Config cfg;
        final List<Item> items;
        final long total; // 0 if any size is unknown
        Ssh ssh;
        long done;

        Batch(Config cfg, List<Item> items) {
            this.cfg = cfg;
            this.items = items;
            long sum = 0;
            for (Item it : items) {
                if (it.size < 0) { sum = 0; break; }
                sum += it.size;
            }
            total = sum;
        }

        void run() {
            for (int i = 0; i < items.size(); i++) {
                Item it = items.get(i);
                wake.acquire(WAKE_MS);
                try {
                    if (ssh == null) ssh = Ssh.open(cfg);
                } catch (Throwable t) { // no connection: the other files would only wait for the same error
                    fail(items.size() - i, Ssh.message(t));
                    return;
                }
                try {
                    upload(it, i);
                    synchronized (lock) { savedCount++; }
                } catch (Ssh.ReadException e) {
                    fail(1, "Can't read " + it.name + ": " + reason(e.getCause()));
                } catch (Throwable t) {
                    fail(1, it.name + ": " + Ssh.message(t));
                }
                done += Math.max(it.size, 0);
            }
        }

        /** Uploads one file. If the connection dropped, reconnects and starts the file again, once. */
        private void upload(Item it, int index) throws Exception {
            try {
                uploadOnce(it, index);
            } catch (Ssh.ReadException e) {
                throw e;
            } catch (Exception e) {
                if (ssh.isAlive()) throw e; // the server refused this file; the connection is fine
                close();
                updateNotif("Reconnecting…", 0, 0);
                try {
                    ssh = reopen();
                } catch (Exception again) { throw e; } // run() tries to connect again for the next file
                uploadOnce(it, index);
            }
        }

        private void uploadOnce(Item it, int index) throws Exception {
            showProgress(index, 0, true);
            try (InputStream in = it.open()) {
                ssh.upload(in, it.name, it.size, sent -> showProgress(index, sent, false));
            }
        }

        private Ssh reopen() throws Exception {
            for (int left = 2; ; left--) { // Wi-Fi may need a moment to come back
                Thread.sleep(3000);
                try { return Ssh.open(cfg); } catch (Exception e) { if (left == 0) throw e; }
            }
        }

        private void showProgress(int index, long sent, boolean force) {
            long now = System.currentTimeMillis();
            if (!force && now - lastNotify < 500) return;
            lastNotify = now;
            wake.acquire(WAKE_MS);
            long up = done + sent;
            String text = "Uploading " + (items.size() > 1 ? (index + 1) + "/" + items.size() + " · " : "")
                    + Formatter.formatShortFileSize(UploadService.this, up);
            if (total > 0) text += " / " + Formatter.formatShortFileSize(UploadService.this, total);
            updateNotif(text, up, total);
        }

        @Override
        public void close() {
            if (ssh != null) try { ssh.close(); } catch (Exception ignored) {}
            ssh = null;
        }
    }

    /** One thing to upload: a URI, or text that becomes a .txt file. */
    private class Item {
        String name;
        long size = -1;
        Uri uri;
        byte[] text;

        InputStream open() throws Ssh.ReadException {
            if (text != null) return new ByteArrayInputStream(text);
            try {
                InputStream is;
                if ("file".equals(uri.getScheme())) {
                    FileInputStream f = new FileInputStream(uri.getPath());
                    // Another app must not be able to share our own private files.
                    if (Os.fstat(f.getFD()).st_uid == Process.myUid()) { f.close(); throw new IOException("not allowed"); }
                    is = f;
                } else {
                    is = getContentResolver().openInputStream(uri);
                }
                if (is == null) throw new IOException("no stream");
                return is;
            } catch (Exception e) { // also SecurityException when the grant is gone
                throw new Ssh.ReadException(e);
            }
        }
    }

    private List<Item> items(Intent in) {
        List<Item> out = new ArrayList<>();
        ClipData clip = in.getClipData();
        for (int i = 0; clip != null && i < clip.getItemCount(); i++) {
            Uri u = clip.getItemAt(i).getUri();
            if (u != null) out.add(uriItem(u, clip.getItemCount() == 1 ? in.getStringExtra("mime") : null));
        }
        String text = in.getStringExtra("text");
        String subject = in.getStringExtra("subject");
        // Text shared along with files is kept too, unless it only repeats a file name.
        for (Item it : out) if (it.name.equals(text)) text = null;
        if (text != null && !text.isEmpty()) {
            if (subject != null && !text.contains(subject)) text = subject + "\n" + text;
            Item it = new Item();
            it.name = "text_" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".txt";
            it.text = text.getBytes(StandardCharsets.UTF_8);
            it.size = it.text.length;
            out.add(it);
        }
        return out;
    }

    private Item uriItem(Uri u, String mime) {
        Item it = new Item();
        it.uri = u;
        if ("file".equals(u.getScheme())) {
            it.name = u.getLastPathSegment();
            it.size = new File(u.getPath()).length();
        } else {
            ContentResolver cr = getContentResolver();
            try (Cursor c = cr.query(u, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME), s = c.getColumnIndex(OpenableColumns.SIZE);
                    if (n >= 0 && !c.isNull(n)) it.name = c.getString(n);
                    if (s >= 0 && !c.isNull(s) && c.getLong(s) > 0) it.size = c.getLong(s); // some providers say 0 for "unknown"
                }
            } catch (Exception ignored) {}
        }
        if (it.name == null || it.name.trim().isEmpty()) {
            String m = null;
            try { m = getContentResolver().getType(u); } catch (Exception ignored) {}
            if (m == null) m = mime;
            String ext = m == null ? null : MimeTypeMap.getSingleton().getExtensionFromMimeType(m);
            it.name = "file_" + System.currentTimeMillis() + (ext != null ? "." + ext : "");
        }
        return it;
    }

    private static String reason(Throwable t) {
        return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
    }

    private void fail(int count, String msg) {
        synchronized (lock) { failedCount += count; lastFailure = msg; }
    }

    private void checkStop() {
        int saved, failed;
        String why;
        synchronized (lock) {
            if (inFlight > 0) return;
            saved = savedCount; failed = failedCount; why = lastFailure;
            savedCount = 0; failedCount = 0; lastFailure = null;
        }
        if (saved + failed > 0) {
            String title = failed == 0 ? "Saved to " + host : saved == 0 ? "Not saved to " + host : "Some items not saved to " + host;
            String body = saved + " saved" + (failed > 0 ? ", " + failed + " failed: " + why : "");
            // Its own id, so that a later success doesn't replace a failure.
            nm.notify(failed == 0 ? NOTIF_DONE : NOTIF_FAILED, builder().setContentTitle(title).setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setSmallIcon(android.R.drawable.stat_sys_upload_done).setAutoCancel(true).build());
        }
        stopForeground(true);
        foreground = false;
        stopSelfResult(lastStartId); // does nothing if a newer share is already on its way
    }

    private Notification.Builder builder() {
        Notification.Builder b = new Notification.Builder(this, CH);
        b.setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE));
        return b;
    }

    private Notification progressNotif(String text, long up, long total) {
        Notification.Builder b = builder().setContentTitle("Saving to " + host).setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_upload).setOngoing(true).setOnlyAlertOnce(true);
        if (total > 0) b.setProgress(1000, (int) (Math.min(up, total) * 1000 / total), false);
        else b.setProgress(0, 0, true);
        return b.build();
    }

    private void updateNotif(String text, long up, long total) {
        nm.notify(NOTIF_PROGRESS, progressNotif(text, up, total));
    }
}
