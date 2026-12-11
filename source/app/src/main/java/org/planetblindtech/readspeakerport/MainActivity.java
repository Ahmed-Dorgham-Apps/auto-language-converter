package org.planetblindtech.readspeakerport;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Voice-pack manager for the standalone ReadSpeaker TTS engine.
 *
 * <p>Voices are grouped into one section per language; every voice can play a
 * sample in its own language or be downloaded. All controls carry spoken
 * descriptions, section titles are accessibility headings, and every state
 * change (sample started, download progress, downloaded, deleted) is announced
 * for TalkBack and Jieshuo.
 */
public final class MainActivity extends Activity {
    private static final int BG = Color.rgb(239, 242, 248);
    private static final int TEXT = Color.rgb(35, 42, 60);
    private static final int MUTED = Color.rgb(103, 113, 135);
    private static final int ACCENT = Color.rgb(77, 91, 158);
    private static final int READY = Color.rgb(47, 122, 91);
    private static final int DELETE_TINT = Color.rgb(176, 63, 74);

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ReadSpeaker-ui");
        t.setDaemon(true);
        return t;
    });
    private final List<StandaloneRuntime.Voice> voices = new ArrayList<>();
    private final Set<String> downloaded = new HashSet<>();
    private final Map<String, Row> rowsById = new HashMap<>();

    private EditText search;
    private TextView status;
    private LinearLayout rows;
    private ProgressDialog progressDialog;
    private AtomicBoolean downloadCancelled;
    private volatile AudioTrack previewTrack;
    private volatile AtomicBoolean previewCancelled;
    private final Runnable renderTask = this::renderVoices;

    private static final class Row {
        final TextView info;
        final ImageButton play;
        final ImageButton action;

        Row(TextView info, ImageButton play, ImageButton action) {
            this.info = info;
            this.play = play;
            this.action = action;
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        buildUi();
        worker.execute(this::loadCatalogue);
    }

    private void loadCatalogue() {
        setStatus(getString(R.string.status_preparing));
        try {
            StandaloneRuntime.prepare(this);
            List<StandaloneRuntime.Voice> loaded = StandaloneRuntime.catalog(this);
            Set<String> ready = new HashSet<>();
            for (StandaloneRuntime.Voice v : loaded) {
                if (StandaloneRuntime.isVoiceDownloaded(this, v)) ready.add(v.id);
            }
            ui.post(() -> {
                voices.clear();
                voices.addAll(loaded);
                downloaded.clear();
                downloaded.addAll(ready);
                setStatus(getString(R.string.status_ready, loaded.size(), ready.size()));
                renderVoices();
            });
            // Warm the engine for a voice that is already on the phone so the
            // first sample does not pay the process start-up cost.
            for (StandaloneRuntime.Voice v : loaded) {
                if (ready.contains(v.id)) {
                    StandaloneRuntime.prewarm(this, v);
                    break;
                }
            }
        } catch (Exception e) {
            final String message = getString(R.string.runtime_error, describe(e));
            ui.post(() -> {
                setStatus(message);
                toast(message);
            });
        }
    }

    private void buildUi() {
        int pad = dp(18);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BG);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(pad, pad, pad, pad);
        scroll.addView(content);
        setContentView(scroll);

        LinearLayout hero = card();
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setPadding(dp(20), dp(18), dp(20), dp(18));
        hero.addView(text(getString(R.string.app_name), 25, TEXT, true), full());
        TextView subtitle = text(getString(R.string.app_subtitle), 14, MUTED, false);
        subtitle.setPadding(0, dp(5), 0, 0);
        hero.addView(subtitle, full());
        TextView instructions = text(getString(R.string.app_instructions), 13, MUTED, false);
        instructions.setPadding(0, dp(10), 0, 0);
        hero.addView(instructions, full());
        content.addView(hero, full());

        search = new EditText(this);
        search.setSingleLine(true);
        search.setTextSize(16);
        search.setHint(getString(R.string.search_hint));
        search.setPadding(dp(16), dp(11), dp(16), dp(11));
        search.setBackground(round(Color.WHITE, dp(16), Color.rgb(223, 228, 238)));
        LinearLayout.LayoutParams sp = full();
        sp.topMargin = dp(16);
        content.addView(search, sp);
        search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int st, int c, int a) {}

            public void onTextChanged(CharSequence s, int st, int before, int count) {}

            public void afterTextChanged(Editable e) {
                // Debounce: rebuilding 100+ rows on every keystroke makes typing
                // feel heavy on a slow phone.
                ui.removeCallbacks(renderTask);
                ui.postDelayed(renderTask, 180);
            }
        });

        status = text("", 13, MUTED, false);
        status.setPadding(dp(5), dp(9), dp(5), 0);
        content.addView(status, full());

        android.widget.Button shareTrace = new android.widget.Button(this);
        shareTrace.setText(getString(R.string.share_trace));
        shareTrace.setTextSize(13);
        shareTrace.setTextColor(Color.WHITE);
        shareTrace.setBackground(round(ACCENT, dp(16), ACCENT));
        LinearLayout.LayoutParams tp = full();
        tp.topMargin = dp(10);
        content.addView(shareTrace, tp);
        shareTrace.setOnClickListener(x -> shareTrace());

        rows = new LinearLayout(this);
        rows.setOrientation(LinearLayout.VERTICAL);
        content.addView(rows, full());
    }

    private void renderVoices() {
        if (rows == null) return;
        rows.removeAllViews();
        rowsById.clear();
        String q = search == null ? "" : search.getText().toString().trim().toLowerCase(Locale.getDefault());
        Map<String, List<StandaloneRuntime.Voice>> groups = new LinkedHashMap<>();
        for (StandaloneRuntime.Voice v : voices) {
            String language = languageName(v.locale);
            String hay = (v.name + " " + v.locale + " " + language).toLowerCase(Locale.getDefault());
            if (!q.isEmpty() && !hay.contains(q)) continue;
            groups.computeIfAbsent(language + " \u00B7 " + languageCode(v.locale), k -> new ArrayList<>()).add(v);
        }
        List<String> keys = new ArrayList<>(groups.keySet());
        Collections.sort(keys, String.CASE_INSENSITIVE_ORDER);
        Comparator<StandaloneRuntime.Voice> order = Comparator
                .comparing((StandaloneRuntime.Voice v) -> v.name.toLowerCase(Locale.ROOT))
                .thenComparing(v -> v.locale);
        int shown = 0;
        for (String key : keys) {
            List<StandaloneRuntime.Voice> list = groups.get(key);
            list.sort(order);
            addHeading(key, list.size());
            for (StandaloneRuntime.Voice v : list) {
                rows.addView(voiceRow(v));
                shown++;
            }
        }
        if (shown == 0) {
            String message = q.isEmpty() ? getString(R.string.no_voices) : getString(R.string.no_match);
            TextView empty = text(message, 14, MUTED, false);
            empty.setPadding(dp(4), dp(12), dp(4), dp(12));
            rows.addView(empty, full());
        }
    }

    private void addHeading(String title, int count) {
        TextView header = text(title, 13, ACCENT, true);
        header.setPadding(dp(5), dp(16), dp(5), dp(7));
        header.setFocusable(true);
        if (Build.VERSION.SDK_INT >= 28) header.setAccessibilityHeading(true);
        header.setContentDescription(getString(R.string.cd_lang_heading, title, count));
        rows.addView(header, full());
    }

    private View voiceRow(final StandaloneRuntime.Voice v) {
        LinearLayout row = card();
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(10), dp(10), dp(10));
        LinearLayout.LayoutParams rp = full();
        rp.bottomMargin = dp(9);
        row.setLayoutParams(rp);

        TextView info = new TextView(this);
        info.setLineSpacing(dp(2), 1f);
        row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageButton play = new ImageButton(this);
        styleIcon(play);
        play.setImageResource(android.R.drawable.ic_media_play);
        play.setImageTintList(ColorStateList.valueOf(ACCENT));
        row.addView(play, iconParams(4));

        ImageButton action = new ImageButton(this);
        styleIcon(action);
        row.addView(action, iconParams(4));

        Row holder = new Row(info, play, action);
        rowsById.put(v.id, holder);
        play.setOnClickListener(x -> playSample(v));
        action.setOnClickListener(x -> {
            if (downloaded.contains(v.id)) confirmDelete(v);
            else startDownload(v);
        });
        updateRow(v);
        return row;
    }

    private void updateRow(StandaloneRuntime.Voice v) {
        Row holder = rowsById.get(v.id);
        if (holder == null) return;
        boolean ready = downloaded.contains(v.id);
        String language = languageName(v.locale);
        String meta = v.locale + " \u00B7 " + language;
        String state = getString(ready ? R.string.state_downloaded : R.string.state_not_downloaded);
        holder.info.setText(styled(v.name, meta, state, ready ? READY : MUTED));
        holder.info.setContentDescription(getString(R.string.cd_row, spoken(v), meta, state));
        holder.play.setVisibility(ready ? View.VISIBLE : View.GONE);
        holder.play.setContentDescription(getString(R.string.cd_play, spoken(v)));
        holder.action.setImageResource(ready
                ? android.R.drawable.ic_menu_delete
                : android.R.drawable.stat_sys_download);
        holder.action.setImageTintList(ColorStateList.valueOf(ready ? DELETE_TINT : ACCENT));
        holder.action.setBackground(plainRound(ready ? Color.rgb(255, 247, 248) : Color.rgb(239, 243, 255), dp(15)));
        holder.action.setContentDescription(getString(ready ? R.string.cd_delete : R.string.cd_download, spoken(v)));
    }

    private void playSample(final StandaloneRuntime.Voice voice) {
        stopPreview();
        final String name = spoken(voice);
        final String sample = SampleTexts.forVoice(voice.locale, name);
        if (!canSpeak(voice, sample)) {
            final String message = getString(R.string.sample_unsupported, name);
            toast(message);
            announce(message);
            return;
        }
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        previewCancelled = cancelled;
        announce(getString(R.string.sample_playing, name));
        worker.execute(() -> {
            AudioTrack player = null;
            try {
                final ByteArrayOutputStream acc = new ByteArrayOutputStream();
                StandaloneRuntime.synthesizeStream(this, voice, sample, 100, 100,
                        (chunk, len) -> acc.write(chunk, 0, len));
                byte[] pcm = acc.toByteArray();
                if (cancelled.get()) return;
                if (pcm.length < 2) throw new IOException(getString(R.string.sample_no_audio));
                int min = AudioTrack.getMinBufferSize(22050, AudioFormat.CHANNEL_OUT_MONO,
                        AudioFormat.ENCODING_PCM_16BIT);
                player = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setSampleRate(22050)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build())
                        .setBufferSizeInBytes(Math.max(Math.max(4096, min), pcm.length))
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build();
                previewTrack = player;
                int written = player.write(pcm, 0, pcm.length, AudioTrack.WRITE_BLOCKING);
                if (written < pcm.length) {
                    throw new IllegalStateException("AudioTrack accepted only " + written + " of "
                            + pcm.length + " PCM bytes");
                }
                if (!cancelled.get()) player.play();
                while (!cancelled.get() && player.getPlaybackHeadPosition() < pcm.length / 2) {
                    Thread.sleep(20);
                }
                if (!cancelled.get()) {
                    final String done = getString(R.string.sample_played, name);
                    toast(done);
                    announce(done);
                }
            } catch (Exception e) {
                final String message = getString(R.string.sample_failed, describe(e));
                toast(message);
                announce(message);
            } finally {
                if (player != null) {
                    try {
                        player.stop();
                    } catch (Exception ignored) {
                    }
                    player.release();
                }
                if (previewTrack == player) previewTrack = null;
            }
        });
    }

    private void stopPreview() {
        AtomicBoolean c = previewCancelled;
        if (c != null) c.set(true);
        StandaloneRuntime.cancel();
        AudioTrack t = previewTrack;
        if (t != null) {
            try {
                t.pause();
                t.flush();
                t.stop();
            } catch (Exception ignored) {
            }
            previewTrack = null;
        }
    }

    private void startDownload(final StandaloneRuntime.Voice voice) {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        downloadCancelled = cancelled;
        final String name = spoken(voice);
        final ProgressDialog dialog = new ProgressDialog(this);
        progressDialog = dialog;
        dialog.setTitle(getString(R.string.dl_title));
        dialog.setMessage(getString(R.string.dl_message, voice.name, 0));
        dialog.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        dialog.setMax(100);
        dialog.setProgress(0);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setButton(DialogInterface.BUTTON_NEGATIVE, getString(R.string.cancel), (d, w) -> {
            cancelled.set(true);
            StandaloneRuntime.cancelDownload();
        });
        dialog.setOnCancelListener(d -> {
            cancelled.set(true);
            StandaloneRuntime.cancelDownload();
        });
        dialog.show();
        announce(getString(R.string.dl_progress, name, 0));
        worker.execute(() -> {
            final int[] lastStep = {-1};
            try {
                StandaloneRuntime.downloadVoice(this, voice, cancelled, (done, total) -> {
                    int pct = (int) Math.min(100, total <= 0 ? 0 : done * 100 / total);
                    int step = pct / 10;
                    if (step != lastStep[0]) {
                        lastStep[0] = step;
                        announce(getString(R.string.dl_progress, name, pct));
                    }
                    ui.post(() -> {
                        if (!cancelled.get() && dialog.isShowing()) {
                            dialog.setProgress(pct);
                            dialog.setMessage(getString(R.string.dl_message, voice.name, pct));
                        }
                    });
                });
                ui.post(() -> {
                    if (dialog.isShowing()) dialog.dismiss();
                    if (progressDialog == dialog) progressDialog = null;
                    downloaded.add(voice.id);
                    updateRow(voice);
                    notifyTtsDataChanged();
                    final String message = getString(R.string.dl_done, name);
                    toast(message);
                    announce(message);
                });
                // Warm the freshly downloaded voice so its first sample is instant.
                StandaloneRuntime.prewarm(this, voice);
            } catch (Exception e) {
                final boolean wasCancelled = cancelled.get()
                        || e instanceof CancellationException
                        || e instanceof InterruptedIOException;
                final String message = wasCancelled
                        ? getString(R.string.dl_cancelled)
                        : getString(R.string.dl_failed) + ": " + describe(e);
                ui.post(() -> {
                    if (dialog.isShowing()) dialog.dismiss();
                    if (progressDialog == dialog) progressDialog = null;
                    if (wasCancelled) {
                        toast(message);
                        announce(message);
                    } else {
                        final String detail = describe(e);
                        new AlertDialog.Builder(this)
                                .setTitle(getString(R.string.dl_failed))
                                .setMessage(detail.isEmpty() ? getString(R.string.dl_failed_msg) : detail)
                                .setPositiveButton(getString(R.string.ok), null)
                                .show();
                        announce(message);
                    }
                });
            }
        });
    }

    private void confirmDelete(final StandaloneRuntime.Voice voice) {
        final String name = spoken(voice);
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.del_title))
                .setMessage(getString(R.string.del_message, name))
                .setNegativeButton(getString(R.string.cancel), null)
                .setPositiveButton(getString(R.string.del_confirm), (d, w) -> worker.execute(() -> {
                    try {
                        StandaloneRuntime.deleteVoice(this, voice);
                        ui.post(() -> {
                            downloaded.remove(voice.id);
                            updateRow(voice);
                            notifyTtsDataChanged();
                            final String message = getString(R.string.del_done, name);
                            toast(message);
                            announce(message);
                        });
                    } catch (Exception e) {
                        final String message = getString(R.string.del_failed, describe(e));
                        toast(message);
                        announce(message);
                    }
                }))
                .show();
    }

    private void shareTrace() {
        worker.execute(() -> {
            String content;
            try {
                java.io.File f = new java.io.File(getFilesDir(), "rs-native.log");
                if (!f.isFile()) {
                    final String message = getString(R.string.trace_none);
                    toast(message);
                    announce(message);
                    return;
                }
                byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
                content = new String(b, java.nio.charset.StandardCharsets.UTF_8);
                if (content.length() > 200000) content = content.substring(content.length() - 200000);
            } catch (Exception e) {
                final String message = getString(R.string.trace_read_failed, describe(e));
                toast(message);
                announce(message);
                return;
            }
            final String out = content;
            ui.post(() -> {
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("text/plain");
                send.putExtra(Intent.EXTRA_SUBJECT, getString(R.string.trace_subject));
                send.putExtra(Intent.EXTRA_TEXT, out);
                try {
                    startActivity(Intent.createChooser(send, getString(R.string.trace_chooser)));
                } catch (Exception e) {
                    toast(getString(R.string.trace_no_app));
                }
            });
        });
    }

    private void notifyTtsDataChanged() {
        try {
            Intent i = new Intent(TextToSpeech.Engine.ACTION_TTS_DATA_INSTALLED);
            i.putExtra(TextToSpeech.Engine.EXTRA_TTS_DATA_INSTALLED, true);
            sendBroadcast(i);
        } catch (Exception ignored) {
        }
    }

    /** True when this build can hand the sentence to the engine in the voice's code page. */
    private static boolean canSpeak(StandaloneRuntime.Voice voice, String sample) {
        try {
            Charset cs = StandaloneRuntime.charsetFor(voice.codePage);
            return cs.newEncoder().canEncode(sample);
        } catch (Throwable t) {
            return false;
        }
    }

    private static String spoken(StandaloneRuntime.Voice v) {
        String n = v.name == null ? v.id : v.name;
        if (n.endsWith(" Neural")) n = n.substring(0, n.length() - " Neural".length()).trim();
        return n;
    }

    private static String languageCode(String locale) {
        int dash = locale.indexOf('-');
        String code = dash > 0 ? locale.substring(0, dash) : locale;
        return code.toUpperCase(Locale.ROOT);
    }

    private static String languageName(String locale) {
        Locale l = Locale.forLanguageTag(locale);
        String name = l.getDisplayLanguage(Locale.getDefault());
        if (name == null || name.isEmpty() || name.equalsIgnoreCase(l.getLanguage())) {
            name = l.getDisplayLanguage(Locale.ENGLISH);
        }
        if (name == null || name.isEmpty()) name = locale;
        return name;
    }

    private static String describe(Throwable t) {
        if (t == null) return "";
        String m = t.getMessage();
        if (m == null || m.isEmpty()) m = t.getClass().getSimpleName();
        return m;
    }

    private CharSequence styled(String name, String meta, String state, int stateColor) {
        SpannableStringBuilder b = new SpannableStringBuilder();
        int start = b.length();
        b.append(name);
        b.setSpan(new StyleSpan(Typeface.BOLD), start, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        b.setSpan(new RelativeSizeSpan(1.12f), start, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        b.append('\n');
        start = b.length();
        b.append(meta);
        b.setSpan(new ForegroundColorSpan(MUTED), start, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        b.append('\n');
        start = b.length();
        b.append(state);
        b.setSpan(new ForegroundColorSpan(stateColor), start, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return b;
    }

    private void setStatus(String message) {
        ui.post(() -> {
            if (status != null) status.setText(message);
        });
        announce(message);
    }

    private void announce(String message) {
        if (message == null) return;
        ui.post(() -> {
            View root = getWindow() == null ? null : getWindow().getDecorView();
            if (root != null) root.announceForAccessibility(message);
        });
    }

    private void toast(String message) {
        ui.post(() -> Toast.makeText(this, message, Toast.LENGTH_LONG).show());
    }

    private void styleIcon(ImageButton button) {
        button.setBackground(plainRound(BG, dp(15)));
        button.setPadding(dp(10), dp(10), dp(10), dp(10));
    }

    private LinearLayout.LayoutParams iconParams(int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(46), dp(46));
        lp.leftMargin = dp(leftMargin);
        return lp;
    }

    private LinearLayout card() {
        LinearLayout v = new LinearLayout(this);
        v.setBackground(round(Color.WHITE, dp(18), Color.rgb(226, 230, 239)));
        v.setElevation(dp(3));
        return v;
    }

    private GradientDrawable round(int color, int radius, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        d.setStroke(dp(1), stroke);
        return d;
    }

    private GradientDrawable plainRound(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(size);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return t;
    }

    private LinearLayout.LayoutParams full() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int n) {
        return Math.round(n * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(renderTask);
        stopPreview();
        ProgressDialog d = progressDialog;
        if (d != null && d.isShowing()) d.dismiss();
        AtomicBoolean c = downloadCancelled;
        if (c != null && c.get()) StandaloneRuntime.cancelDownload();
        worker.shutdownNow();
        super.onDestroy();
    }
}
