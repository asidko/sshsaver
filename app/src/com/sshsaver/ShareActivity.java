package com.sshsaver;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/** Invisible activity: receives the share and hands it to UploadService. */
public class ShareActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Intent in = getIntent();
        if (!Config.isConfigured(this)) {
            Toast.makeText(this, "Set up SSH Saver first", Toast.LENGTH_LONG).show();
            // Our own task, not the sharing app's.
            startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            finish();
            return;
        }
        List<Uri> files = files(in);
        CharSequence text = in.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (files.isEmpty() && (text == null || text.length() == 0)) {
            Toast.makeText(this, "Nothing to save", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        Intent svc = new Intent(this, UploadService.class)
                .putExtra("subject", in.getStringExtra(Intent.EXTRA_SUBJECT))
                .putExtra("mime", in.getType());
        if (text != null && text.length() > 0) svc.putExtra("text", text.toString());
        int skipped = UploadService.start(this, svc, files);
        Toast.makeText(this, skipped == 0 ? "Saving to SSH machine…" : "Can't read " + skipped + " of the shared files",
                Toast.LENGTH_SHORT).show();
        finish();
    }

    /** EXTRA_STREAM first: ClipData usually mirrors it, but some apps put only a preview or text there. */
    private static List<Uri> files(Intent in) {
        List<Uri> out = new ArrayList<>();
        Object stream = in.getExtras() == null ? null : in.getExtras().get(Intent.EXTRA_STREAM);
        if (stream instanceof Uri) out.add((Uri) stream);
        else if (stream instanceof List) for (Object o : (List<?>) stream) if (o instanceof Uri) out.add((Uri) o);
        ClipData clip = in.getClipData();
        if (out.isEmpty() && clip != null)
            for (int i = 0; i < clip.getItemCount(); i++)
                if (clip.getItemAt(i).getUri() != null) out.add(clip.getItemAt(i).getUri());
        return out;
    }
}
