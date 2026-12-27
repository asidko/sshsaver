package com.sshsaver;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.TypedArray;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** A scrolling column plus the shared widgets. Colors come from the system light/dark theme. */
abstract class Ui extends Activity {
    LinearLayout root;
    int ink, paper, grey, line; // from theme

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        TypedArray a = obtainStyledAttributes(new int[]{android.R.attr.textColorPrimary,
                android.R.attr.colorBackground, android.R.attr.textColorSecondary});
        ink = a.getColor(0, 0xFF000000);
        paper = a.getColor(1, 0xFFFFFFFF);
        grey = a.getColor(2, 0xFF666666);
        a.recycle();
        line = (grey & 0x00FFFFFF) | 0x66000000;

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(paper);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(28), dp(28), dp(28), dp(28));
        sv.addView(root);
        setContentView(sv);
    }

    int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    GradientDrawable box(int fill, int stroke, int radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(radius);
        if (stroke != 0) g.setStroke(dp(1) + 1, stroke);
        return g;
    }

    TextView tv(CharSequence t, float size, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setTextSize(size);
        v.setTextColor(color);
        if (bold) v.setTypeface(Typeface.DEFAULT_BOLD);
        return v;
    }

    TextView primary(String label, View.OnClickListener l) {
        TextView b = tv(label, 21, l == null ? grey : ink, true);
        b.setGravity(Gravity.CENTER);
        GradientDrawable bg = box((ink & 0x00FFFFFF) | 0x10000000, 0, dp(14));
        bg.setStroke(dp(2), l == null ? line : ink);
        b.setBackground(bg);
        b.setMinHeight(dp(76));
        if (l != null) b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(8);
        root.addView(b, lp);
        return b;
    }

    TextView link(String label, View.OnClickListener l) {
        TextView v = tv(label, 16, grey, false);
        v.setPaintFlags(v.getPaintFlags() | Paint.UNDERLINE_TEXT_FLAG);
        v.setGravity(Gravity.CENTER);
        v.setPadding(0, dp(12), 0, dp(12));
        v.setOnClickListener(l);
        root.addView(v, new LinearLayout.LayoutParams(-1, -2));
        return v;
    }

    void open(String url) {
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); }
        catch (ActivityNotFoundException e) { toast("No browser found"); }
    }

    void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
}
