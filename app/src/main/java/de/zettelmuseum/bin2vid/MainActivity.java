package de.zettelmuseum.bin2vid;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Small, single-screen SAF-based interface. */
public class MainActivity extends Activity {
    private static final int PICK_BINARY = 100;
    private static final int SAVE_VIDEO = 101;
    private static final int PICK_VIDEO = 102;
    private static final int SAVE_BINARY = 103;

    private static final int MODE_ENCODE = 1;
    private static final int MODE_DECODE = 2;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Button encodeButton;
    private Button decodeButton;
    private EditText quoteInput;
    private ProgressBar progressBar;
    private TextView status;
    private int mode;
    private Uri inputUri;
    private boolean busy;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(dp(22), dp(28), dp(22), dp(20));
        root.setBackgroundColor(Color.rgb(15, 23, 38));

        TextView title = new TextView(this);
        title.setText("Bin2Vid");
        title.setTextColor(Color.rgb(235, 230, 215));
        title.setTextSize(30);
        title.setGravity(Gravity.CENTER);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(title, matchWrap());

        TextView subtitle = new TextView(this);
        subtitle.setText("Wähle eine Datei und gib das Zitat ein, das im Video eingeblendet wird. Aus dem MP4 lässt sich die Datei wiederherstellen.");
        subtitle.setTextColor(Color.rgb(176, 190, 202));
        subtitle.setTextSize(15);
        subtitle.setGravity(Gravity.CENTER);
        subtitle.setPadding(0, dp(10), 0, dp(18));
        root.addView(subtitle, matchWrap());

        TextView quoteLabel = new TextView(this);
        quoteLabel.setText("Zitat im Video");
        quoteLabel.setTextColor(Color.rgb(220, 216, 205));
        quoteLabel.setTextSize(14);
        quoteLabel.setGravity(Gravity.START);
        root.addView(quoteLabel, matchWrap());

        quoteInput = new EditText(this);
        quoteInput.setText("Nutze jeden Tag, denn das Leben ist nur Jetzt");
        quoteInput.setTextColor(Color.rgb(245, 241, 229));
        quoteInput.setHintTextColor(Color.rgb(133, 151, 169));
        quoteInput.setTextSize(16);
        quoteInput.setGravity(Gravity.TOP | Gravity.START);
        quoteInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        quoteInput.setMinLines(2);
        quoteInput.setMaxLines(3);
        quoteInput.setFilters(new InputFilter[] { new InputFilter.LengthFilter(72) });
        quoteInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        quoteInput.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                Color.rgb(91, 123, 139)));
        LinearLayout.LayoutParams quoteParams = matchWrap();
        quoteParams.bottomMargin = dp(18);
        root.addView(quoteInput, quoteParams);

        encodeButton = makeButton("Binärdatei  →  Zitatvideo");
        root.addView(encodeButton, matchWrap());
        encodeButton.setOnClickListener(v -> chooseBinary());

        decodeButton = makeButton("MP4  →  Binärdatei");
        LinearLayout.LayoutParams secondButton = matchWrap();
        secondButton.topMargin = dp(12);
        root.addView(decodeButton, secondButton);
        decodeButton.setOnClickListener(v -> chooseVideo());

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        progressBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams progressParams = matchWrap();
        progressParams.topMargin = dp(26);
        root.addView(progressBar, progressParams);

        status = new TextView(this);
        status.setText("Offline-Verarbeitung · H.264 / MP4 · Fehlerkorrektur");
        status.setTextColor(Color.rgb(170, 183, 197));
        status.setTextSize(13);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(4), dp(18), dp(4), dp(8));
        root.addView(status, matchWrap());

        TextView details = new TextView(this);
        details.setText("Das Zitat steht groß und zentral direkt über der individuellen Kunstgrafik. "
                + "Jedes Video erhält eigene Farben und Formen; die Datenkodierung läuft auch unter den Buchstaben weiter. "
                + "Nach einer Neukomprimierung immer die Wiederherstellung prüfen.");
        details.setTextColor(Color.rgb(133, 151, 169));
        details.setTextSize(12);
        details.setGravity(Gravity.CENTER);
        details.setPadding(dp(4), dp(14), dp(4), 0);
        root.addView(details, matchWrap());

        setContentView(root);
    }

    private Button makeButton(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(16);
        button.setAllCaps(false);
        button.setTextColor(Color.rgb(245, 241, 229));
        button.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                Color.rgb(55, 91, 112)));
        button.setMinHeight(dp(58));
        return button;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void chooseBinary() {
        if (busy) return;
        mode = MODE_ENCODE;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_TITLE, "Quelldatei");
        startActivityForResult(intent, PICK_BINARY);
    }

    private void chooseVideo() {
        if (busy) return;
        mode = MODE_DECODE;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("video/mp4");
        startActivityForResult(intent, PICK_VIDEO);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }

        if (requestCode == PICK_BINARY) {
            inputUri = data.getData();
            Intent output = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            output.addCategory(Intent.CATEGORY_OPENABLE);
            output.setType("video/mp4");
            output.putExtra(Intent.EXTRA_TITLE, baseName(inputUri) + ".mp4");
            startActivityForResult(output, SAVE_VIDEO);
        } else if (requestCode == PICK_VIDEO) {
            inputUri = data.getData();
            Intent output = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            output.addCategory(Intent.CATEGORY_OPENABLE);
            output.setType("application/octet-stream");
            output.putExtra(Intent.EXTRA_TITLE, baseName(inputUri) + ".bin");
            startActivityForResult(output, SAVE_BINARY);
        } else if (requestCode == SAVE_VIDEO) {
            startJob(data.getData(), MODE_ENCODE);
        } else if (requestCode == SAVE_BINARY) {
            startJob(data.getData(), MODE_DECODE);
        }
    }

    private String baseName(Uri uri) {
        String name = uri.getLastPathSegment();
        if (name == null || name.trim().isEmpty()) {
            name = "bin2vid";
        }
        int slash = name.lastIndexOf('/');
        if (slash >= 0) name = name.substring(slash + 1);
        int dot = name.lastIndexOf('.');
        if (dot > 0) name = name.substring(0, dot);
        name = name.replaceAll("[^A-Za-z0-9._ -]", "_");
        return name.isEmpty() ? "bin2vid" : name;
    }

    private void startJob(Uri outputUri, int jobMode) {
        if (busy || inputUri == null || outputUri == null) return;
        busy = true;
        encodeButton.setEnabled(false);
        decodeButton.setEnabled(false);
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setProgress(0);
        status.setText(jobMode == MODE_ENCODE
                ? "Binärdatei wird verarbeitet …"
                : "MP4 wird gelesen …");

        final String quote = jobMode == MODE_ENCODE
                ? quoteInput.getText().toString().trim() : "";
        worker.execute(() -> {
            try {
                VideoPipeline.ProgressListener listener = (percent, message) ->
                        runOnUiThread(() -> {
                            progressBar.setProgress(percent);
                            status.setText(message);
                        });
                if (jobMode == MODE_ENCODE) {
                    VideoPipeline.encode(this, inputUri, outputUri, quote, listener);
                } else {
                    VideoPipeline.decode(this, inputUri, outputUri, listener);
                }
                runOnUiThread(() -> finishJob(true, "Fertig. Die Ausgabedatei wurde gespeichert."));
            } catch (Exception error) {
                String message = error.getMessage();
                if (message == null || message.trim().isEmpty()) {
                    message = error.getClass().getSimpleName();
                }
                final String result = message;
                runOnUiThread(() -> finishJob(false, "Fehler: " + result));
            }
        });
    }

    private void finishJob(boolean success, String message) {
        busy = false;
        encodeButton.setEnabled(true);
        decodeButton.setEnabled(true);
        progressBar.setProgress(success ? 100 : 0);
        progressBar.setVisibility(success ? View.VISIBLE : View.GONE);
        status.setText(message);
    }

    @Override
    protected void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }
}
