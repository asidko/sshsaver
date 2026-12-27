package com.sshsaver;

import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/** App info, a manual update check and issue reporting. */
public class About extends Ui {
    private static final String AUTHOR = "https://github.com/asidko";
    private static final String REPO = AUTHOR + "/sshsaver";
    private static final String RELEASES = REPO + "/releases";
    private static final String LATEST = "https://api.github.com/repos/asidko/sshsaver/releases/latest";

    /** Outlives rotation. Touched only on the main thread. */
    private static class Check { About screen; boolean running; String text; String url; }

    private Check check;
    private LinearLayout status;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Object kept = getLastNonConfigurationInstance();
        check = kept instanceof Check ? (Check) kept : new Check();
        check.screen = this;

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_launcher);
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(88), dp(88));
        ip.gravity = Gravity.CENTER_HORIZONTAL;
        root.addView(icon, ip);
        center(tv(getString(R.string.app_name), 28, ink, true), 12);
        center(tv(version(), 16, grey, false), 2);

        View gap = new View(this);
        root.addView(gap, new LinearLayout.LayoutParams(-1, dp(12)));
        row("Author", "asidko", AUTHOR);
        row("Source code", "GitHub", REPO);
        row("License", "MIT", REPO + "/blob/HEAD/LICENSE");
        row("JSch", "BSD", "https://github.com/mwiede/jsch/blob/master/LICENSE.txt");
        row("Bouncy Castle", "MIT", "https://www.bouncycastle.org/licence.html");

        root.addView(new View(this), new LinearLayout.LayoutParams(-1, dp(16)));
        primary("Check for updates", v -> check());
        status = new LinearLayout(this);
        status.setOrientation(LinearLayout.VERTICAL);
        root.addView(status);
        link("Report an issue", v -> open(issueUrl(issueBody(version(), Build.VERSION.RELEASE,
                Build.MANUFACTURER + " " + Build.MODEL, Build.SUPPORTED_ABIS[0]))));
        showStatus();
    }

    @Override public Object onRetainNonConfigurationInstance() { return check; }

    @Override
    protected void onDestroy() {
        if (check.screen == this) check.screen = null;
        super.onDestroy();
    }

    private void center(TextView v, int top) {
        v.setGravity(Gravity.CENTER);
        v.setPadding(0, dp(top), 0, 0);
        root.addView(v, new LinearLayout.LayoutParams(-1, -2));
    }

    private void row(String name, String value, String url) {
        LinearLayout r = new LinearLayout(this);
        r.setPadding(0, dp(13), 0, dp(13));
        r.addView(tv(name, 16, ink, false), new LinearLayout.LayoutParams(0, -2, 1));
        r.addView(tv(value + " ›", 16, grey, false));
        r.setOnClickListener(v -> open(url));
        root.addView(r, new LinearLayout.LayoutParams(-1, -2));
        View sep = new View(this);
        sep.setBackgroundColor(line);
        root.addView(sep, new LinearLayout.LayoutParams(-1, 1));
    }

    private String version() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (PackageManager.NameNotFoundException e) { return "?"; }
    }

    // ---------------------------------------------------------------- update check

    private void showStatus() {
        status.removeAllViews();
        if (check.text == null) return;
        TextView t = tv(check.text, 16, ink, false);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(14), 0, 0);
        status.addView(t, new LinearLayout.LayoutParams(-1, -2));
        if (check.url == null) return;
        String url = check.url;
        TextView l = link("Open release page", v -> open(url));
        root.removeView(l);
        status.addView(l);
    }

    private void check() {
        if (check.running) return;
        Check c = check;
        String current = version();
        c.running = true;
        c.text = "Checking…";
        c.url = null;
        showStatus();
        android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        new Thread(() -> {
            String[] r = fetch(current);
            main.post(() -> {
                c.running = false;
                c.text = r[0];
                c.url = r[1];
                if (c.screen != null) c.screen.showStatus();
            });
        }, "update-check").start();
    }

    /** {message, release page or null}. */
    private static String[] fetch(String current) {
        HttpURLConnection h = null;
        try {
            h = (HttpURLConnection) new URL(LATEST).openConnection();
            h.setConnectTimeout(10000);
            h.setReadTimeout(10000);
            h.setRequestProperty("User-Agent", "sshsaver");
            h.setRequestProperty("Accept", "application/vnd.github+json");
            int code = h.getResponseCode();
            if (code == 404) return new String[]{"No release published yet", RELEASES};
            if (code == 429 || code == 403) return new String[]{"GitHub rate limit reached, try again in an hour", RELEASES};
            if (code != 200) return new String[]{"GitHub answered with error " + code, RELEASES};
            JSONObject j = new JSONObject(read(h.getInputStream()));
            String tag = j.getString("tag_name");
            if (compareVersions(tag, current) <= 0) return new String[]{"You are on the latest version", null};
            String page = j.optString("html_url");
            return new String[]{"Version " + tag.replaceFirst("^[vV]", "") + " is available",
                    page.startsWith(REPO + "/") ? page : RELEASES};
        } catch (IOException e) {
            return new String[]{"Can't reach GitHub, check your connection", RELEASES};
        } catch (Exception e) { // bad JSON or version tag
            return new String[]{"Can't read the latest version", RELEASES};
        } finally {
            if (h != null) h.disconnect();
        }
    }

    private static String read(InputStream in) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = i.read(b)) > 0; ) {
                o.write(b, 0, n);
                if (o.size() > 1 << 20) throw new IOException("too large");
            }
            return o.toString("UTF-8");
        }
    }

    // ---------------------------------------------------------------- Android-free, unit tested

    /** Negative, 0 or positive. Compares numerically: 1.10.0 > 1.9.0, v1.2 == 1.2.0; -suffix and +build are ignored. */
    static int compareVersions(String a, String b) {
        String[] x = parts(a), y = parts(b);
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int c = Integer.compare(i < x.length ? Integer.parseInt(x[i]) : 0, i < y.length ? Integer.parseInt(y[i]) : 0);
            if (c != 0) return c;
        }
        return 0;
    }

    private static String[] parts(String v) {
        return v.trim().replaceFirst("^[vV]", "").replaceFirst("[-+].*$", "").split("\\.", -1);
    }

    static String issueBody(String appVersion, String androidVersion, String device, String abi) {
        return "**What happened**\n\n\n**What you expected**\n\n\n**Steps to reproduce**\n\n1. \n\n**Environment**\n\n"
                + "- App version: " + appVersion + "\n"
                + "- Android version: " + androidVersion + "\n"
                + "- Device: " + device + "\n"
                + "- ABI: " + abi + "\n"
                + "- SSH server and OS on the machine: \n"
                + "- App you shared from, file type and size: \n\n"
                + "<!-- Never post your password, private key, passphrase or host address. Check screenshots for them too. -->\n";
    }

    static String issueUrl(String body) {
        try {
            return REPO + "/issues/new?template=bug_report.md&body=" + URLEncoder.encode(body, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) { throw new AssertionError(e); }
    }
}
