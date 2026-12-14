package app.wayfarer.two;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.location.Location;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONObject;

/** The single screen: an antique chart-room page with a compass rose, the two bearings, and the controls. */
public final class MainActivity extends Activity {
    private static final int PAPER = 0xFFEDE1C4, CARD = 0xFFF6EDD6, INK = 0xFF2F281E, BRASS = 0xFF846334, SEPIA = 0xFFB9A47A, GREEN = 0xFF2F5B46, OXBLOOD = 0xFF7A2E24;
    private static final int REQUEST_LOCATION = 10, REQUEST_NOTIFICATIONS = 11, REQUEST_BACKGROUND = 12;
    private static final int PRIMARY = 0, PLAIN = 1, WARNING = 2;
    private static final String[] WINDS = { "north", "north-east", "east", "south-east", "south", "south-west", "west", "north-west" };
    private static final Pattern INVITATION = Pattern.compile("WAY1\\.[A-Za-z0-9_-]{40,4000}");

    final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService work = Executors.newSingleThreadExecutor();      // what the person asked for
    private final ExecutorService lookups = Executors.newSingleThreadExecutor();   // quiet refreshes while the app is open
    private final AtomicBoolean lookupQueued = new AtomicBoolean();
    float density;
    Typeface serifNormal, serifBold, serifItalic;
    private JSONObject pairing = new JSONObject();
    private boolean resumed, pairingLoaded, busy, settingUpAlwaysOn;
    private String cachedServerUrl = "", cachedServerHost = "";
    private double lastMeLat = Double.NaN, lastMeLon = Double.NaN, lastPeerLat = Double.NaN, lastPeerLon = Double.NaN;
    private float cachedDistance, cachedBearing = Float.NaN;
    private AlertDialog activeDialog;
    private LinearLayout page, companionCard, selfCard;
    private CompassRose rose;
    private TextView status, theirs, theirsDetail, mine, mineDetail, pairInfo, alwaysNote;
    private Button share, map, create, join, invite, disconnect, forget, always, precision;
    private Button[] pairButtons;

    final Runnable redraw = new Runnable() {
        @Override public void run() {
            render();
        }
    };
    final Runnable refresh = new Runnable() {
        @Override public void run() {
            lookUp();
            handler.postDelayed(this, 20_000);
        }
    };

    // ---------------------------------------------------------------- Building the page

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) settingUpAlwaysOn = state.getBoolean("alwaysOnFlow", false);
        density = getResources().getDisplayMetrics().density;
        serifNormal = Typeface.create(Typeface.SERIF, Typeface.NORMAL);
        serifBold = Typeface.create(Typeface.SERIF, Typeface.BOLD);
        serifItalic = Typeface.create(Typeface.SERIF, Typeface.ITALIC);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(PAPER);
        scroll.setFillViewport(true);
        page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(22), dp(20), dp(22), dp(28));
        scroll.addView(page);
        if (Build.VERSION.SDK_INT >= 35) {   // Android 15+ draws edge to edge: keep clear of the system bars
            scroll.setOnApplyWindowInsetsListener((view, insets) -> {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return WindowInsets.CONSUMED;
            });
        }
        setContentView(scroll);

        centered(caps(page, "A PRIVATE ATLAS  ·  FOR TWO"));
        TextView title = centered(text(page, "Wayfarer", 46, INK, serifNormal));
        title.setPadding(0, 0, 0, 0);
        centered(text(page, "Two paths, one shared horizon", 16, BRASS, serifItalic));
        page.addView(new Flourish(), new LinearLayout.LayoutParams(-1, dp(22)));

        rose = new CompassRose();
        page.addView(rose, new LinearLayout.LayoutParams(-1, dp(318)));
        status = centered(text(page, "", 15, GREEN, serifItalic));
        status.setPadding(dp(6), dp(2), dp(6), dp(10));

        LinearLayout companion = companionCard = card("YOUR COMPANION");
        theirs = text(companion, "", 21, INK, serifNormal);
        theirsDetail = text(companion, "", 14, BRASS, serifNormal);
        map = button(companion, "Open in maps", PLAIN, this::openMap);

        LinearLayout self = selfCard = card("YOUR BEARING");
        mine = text(self, "", 21, INK, serifNormal);
        mineDetail = text(self, "", 14, BRASS, serifNormal);

        share = button(page, "Begin sharing", PRIMARY, this::toggleSharing);

        section("THE PAIR");
        pairInfo = text(page, "", 14, INK, serifNormal);
        create = button(page, "Create our pair", PRIMARY, this::createDialog);
        join = button(page, "Join with an invitation", PLAIN, this::joinDialog);
        invite = button(page, "Send a fresh invitation", PLAIN, this::freshInvitation);
        disconnect = button(page, "Disconnect this pair", WARNING, this::disconnect);
        forget = button(page, "Forget this pair", WARNING, this::forgetPair);
        pairButtons = new Button[] { create, join, invite, disconnect, forget };

        section("KEEPING WATCH");
        always = button(page, "", PLAIN, this::toggleAlwaysOn);
        alwaysNote = text(page, "", 13, BRASS, serifNormal);
        precision = button(page, "", PLAIN, this::togglePrecision);
        button(page, "Phone settings for Wayfarer", PLAIN, this::openAppSettings);

        page.addView(new Flourish(), new LinearLayout.LayoutParams(-1, dp(30)));
        text(page, "Only your latest location is exchanged, encrypted so that the server cannot read it. No trail is kept. "
            + "Sharing always shows in Android's notifications, and either of you can stop at any time.", 12, BRASS, serifNormal);
        text(page, "The rose is drawn north-up and shows direction only. \"Open in maps\" hands the position to the map app you choose.", 12, BRASS, serifNormal);

        render();
        loadPairing(true);
    }

    int dp(float value) { return (int) (value * density + .5f); }

    private TextView text(ViewGroup parent, String content, float size, int color, Typeface face) {
        TextView view = new TextView(this);
        view.setText(content);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setTypeface(face);
        view.setLineSpacing(dp(2), 1f);
        view.setPadding(0, dp(4), 0, dp(4));
        parent.addView(view, new LinearLayout.LayoutParams(-1, -2));
        return view;
    }

    private TextView caps(ViewGroup parent, String content) {
        TextView view = text(parent, content, 11, BRASS, serifNormal);
        view.setLetterSpacing(.2f);
        return view;
    }

    private TextView centered(TextView view) { view.setGravity(Gravity.CENTER_HORIZONTAL); return view; }

    private void section(String name) {
        page.addView(new Flourish(), new LinearLayout.LayoutParams(-1, dp(34)));
        centered(caps(page, name));
    }

    private LinearLayout card(String heading) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable paper = new GradientDrawable();
        paper.setColor(CARD);
        paper.setCornerRadius(dp(4));
        paper.setStroke(dp(1), SEPIA);
        box.setBackground(paper);
        box.setPadding(dp(18), dp(12), dp(18), dp(14));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(0, dp(6), 0, dp(8));
        page.addView(box, params);
        caps(box, heading);
        return box;
    }

    private Button button(ViewGroup parent, String label, int kind, Runnable action) {
        Button view = new Button(this);
        view.setText(label);
        view.setAllCaps(false);
        view.setTextSize(16);
        view.setTypeface(serifBold);
        view.setTextColor(kind == PRIMARY ? PAPER : kind == WARNING ? OXBLOOD : INK);
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(4));
        shape.setColor(kind == PRIMARY ? INK : kind == WARNING ? PAPER : CARD);
        shape.setStroke(dp(1), kind == PRIMARY ? INK : kind == WARNING ? OXBLOOD : BRASS);
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x40846334), shape, null));
        view.setStateListAnimator(null);   // flat, like print
        view.setMinHeight(dp(50));
        view.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(0, dp(6), 0, dp(4));
        parent.addView(view, params);
        return view;
    }

    private static void show(View view, boolean visible) { view.setVisibility(visible ? View.VISIBLE : View.GONE); }
    private static void enable(Button view, boolean enabled) { view.setEnabled(enabled); view.setAlpha(enabled ? 1f : .45f); }
    private static void set(TextView view, String value) { if (!view.getText().toString().equals(value)) view.setText(value); }

    // ---------------------------------------------------------------- Lifecycle and background work

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("alwaysOnFlow", settingUpAlwaysOn);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (pairingLoaded) loadPairing(false);
        render();
        handler.removeCallbacks(refresh);
        handler.post(refresh);
    }

    @Override protected void onPause() {
        resumed = false;
        handler.removeCallbacks(redraw);
        handler.removeCallbacks(refresh);
        super.onPause();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (activeDialog != null) { activeDialog.dismiss(); activeDialog = null; }
        work.shutdown();
        lookups.shutdown();
        super.onDestroy();
    }

    private void loadPairing(boolean initial) {
        if (work.isShutdown()) return;
        try {
            work.execute(() -> {
                JSONObject loaded = null;
                boolean failed = false;
                try { loaded = Vault.load(getApplicationContext()); }
                catch (Exception unreadable) { failed = true; }
                final JSONObject finalLoaded = loaded;
                final boolean finalFailed = failed;
                ui(() -> {
                    if (finalFailed && initial) message("The saved pairing could not be unlocked. Pair your phones again.");
                    if (!finalFailed && finalLoaded != null && (!finalLoaded.has("device") || Vault.current(finalLoaded))) pairing = finalLoaded;
                    pairingLoaded = true;
                    render();
                    if (initial) lookUp();
                });
            });
        } catch (RuntimeException ignored) {}
    }

    private void ui(Runnable task) { runOnUiThread(() -> { if (!isFinishing() && !isDestroyed()) task.run(); }); }
    private void message(String content) { Toast.makeText(this, content, Toast.LENGTH_LONG).show(); }
    private AlertDialog.Builder dialog(String title, String content) { return new AlertDialog.Builder(this).setTitle(title).setMessage(content); }

    private AlertDialog showDialog(AlertDialog.Builder builder) {
        if (activeDialog != null && activeDialog.isShowing()) activeDialog.dismiss();
        AlertDialog created = builder.create();
        created.setOnDismissListener(d -> { if (activeDialog == created) activeDialog = null; });
        activeDialog = created;
        created.show();
        return created;
    }

    private interface Job { void run() throws Exception; }

    /** Runs one requested action off the main thread; a second request waits until the first is done. */
    private void run(Job job) {
        if (busy || isFinishing() || isDestroyed() || work.isShutdown()) return;
        busy = true;
        render();
        try {
            work.execute(() -> {
                try { job.run(); }
                catch (java.net.UnknownHostException | java.net.SocketTimeoutException | java.net.ConnectException offline) { ui(() -> message("Could not reach the server. Check the address and your internet connection.")); }
                catch (Exception failed) { ui(() -> message(failed.getMessage() == null ? "That did not work. Check your connection and try again." : failed.getMessage())); }
                finally { ui(() -> { busy = false; render(); }); }
            });
        } catch (RuntimeException shutDown) { busy = false; }
    }

    /** Fetches the companion's latest location. While sharing, the service does it (and uploads too). */
    void lookUp() {
        if (!resumed || !pairingLoaded || busy || !pairing.has("device") || Vault.gone(this) || isFinishing() || isDestroyed() || lookups.isShutdown()) return;
        if (SharingService.running && Vault.enabled(this)) {
            try { startService(new Intent(this, SharingService.class).setAction(SharingService.SYNC)); } catch (RuntimeException ignored) {}
            return;
        }
        if (!lookupQueued.compareAndSet(false, true)) return;
        final JSONObject current = pairing;
        try {
            lookups.execute(() -> {
                try { Sync.exchange(getApplicationContext(), current, false); }
                catch (Exception shownAsProblem) {}
                finally { lookupQueued.set(false); }
                ui(this::render);
            });
        } catch (RuntimeException shutDown) { lookupQueued.set(false); }
    }

    // ---------------------------------------------------------------- Showing the current state

    static String ago(long millis) {
        long seconds = Math.max(0, millis) / 1000;
        if (seconds < 10) return "just now";
        if (seconds < 60) return seconds + " seconds ago";
        long minutes = seconds / 60;
        if (minutes < 60) return minutes == 1 ? "a minute ago" : minutes + " minutes ago";
        long hours = minutes / 60;
        return hours == 1 ? "an hour ago" : hours + " hours ago";
    }

    static String coordinates(double lat, double lon) {
        return String.format(Locale.US, "%.5f° %s, %.5f° %s", Math.abs(lat), lat >= 0 ? "N" : "S", Math.abs(lon), lon >= 0 ? "E" : "W");
    }

    static String distance(float metres) {
        if (metres < 1000) return String.format(Locale.US, "%.0f m", metres);
        return String.format(Locale.US, metres < 100_000 ? "%.1f km" : "%.0f km", metres / 1000);
    }

    static String accuracy(double metres) { return metres < 0 ? "accuracy not reported" : String.format(Locale.US, "within %.0f m", metres); }

    private String serverHost(String serverUrl) {
        if (!serverUrl.equals(cachedServerUrl)) {
            cachedServerUrl = serverUrl;
            String parsed = serverUrl.isEmpty() ? "" : Uri.parse(serverUrl).getHost();
            cachedServerHost = parsed == null ? "" : parsed;
        }
        return cachedServerHost;
    }

    private void scheduleRedraw(boolean active, boolean chosen, boolean running, JSONObject peer, long peerAge) {
        handler.removeCallbacks(redraw);
        if (resumed && pairingLoaded && active && (chosen || running || peer != null || !Sync.known)) {
            boolean recent = (peer != null && peerAge < 60_000)
                || (Sync.ownSentAt > 0 && android.os.SystemClock.elapsedRealtime() - Sync.ownSentAt < 60_000);
            long delay = recent || running ? 2000 : 15_000;
            handler.postDelayed(redraw, delay);
        }
    }

    void render() {
        if (status == null) return;
        boolean hasPair = pairingLoaded && pairing.has("device"), gone = hasPair && Vault.gone(this), active = hasPair && !gone;
        boolean chosen = Vault.enabled(this), running = SharingService.running, on = active && chosen && running;
        Location me = on ? Sync.own : null;
        Sync.PeerSnapshot snap = active ? Sync.snapshot : null;
        long peerAge = snap == null ? 0 : snap.ageNow();
        if (snap != null && snap.location != null && peerAge >= Sync.PEER_TTL) {
            Sync.clearPeerIfExpired(snap);
            snap = null;
        }
        JSONObject peer = snap == null ? null : snap.location;

        String line;
        if (!pairingLoaded) line = "Opening your saved pairing…";
        else if (!hasPair) line = "Pair with your one trusted person to begin.";
        else if (gone) line = "This pair no longer exists on the server. Forget it below, then pair again.";
        else if (on) line = SharingService.status;
        else if (chosen) line = SharingService.status.isEmpty() ? "Sharing was interrupted. Tap Resume sharing." : SharingService.status;
        else line = "Sharing is off. Your whereabouts remain your own.";
        if (active && !on && Sync.problem != null) line += "\n" + Sync.problem;
        set(status, line);

        float bearing = Float.NaN;
        String caption;
        if (!active) {
            set(theirs, "No companion yet");
            set(theirsDetail, gone ? "The pair was disconnected, or the server was reset." : "Pair your two phones to find each other here.");
            caption = "Awaiting two bearings";
        } else if (peer == null) {
            boolean waiting = Sync.known && !Sync.paired;
            set(theirs, !Sync.known ? "Consulting the charts…" : waiting ? "Awaiting your companion" : "Not sharing at present");
            set(theirsDetail, !Sync.known ? "Asking your server for the latest position." : waiting ? "Your invitation has not been used yet." : "Your companion has paused, or has not shared a position in the last day.");
            caption = waiting ? "Awaiting your companion" : "Awaiting two bearings";
        } else {
            double lat = peer.optDouble("lat"), lon = peer.optDouble("lon");
            String seen = accuracy(peer.optDouble("accuracy", -1)) + "  ·  " + (peerAge > 180_000 ? "last seen " : "seen ") + ago(peerAge);
            if (me != null) {
                double meLat = me.getLatitude(), meLon = me.getLongitude();
                if (meLat != lastMeLat || meLon != lastMeLon || lat != lastPeerLat || lon != lastPeerLon) {
                    float[] result = new float[2];
                    Location.distanceBetween(meLat, meLon, lat, lon, result);
                    cachedDistance = result[0];
                    cachedBearing = (result[1] + 360) % 360;
                    lastMeLat = meLat; lastMeLon = meLon; lastPeerLat = lat; lastPeerLon = lon;
                }
                bearing = cachedBearing;
                String wind = WINDS[Math.round(bearing / 45f) % 8];
                boolean together = cachedDistance < 30;
                set(theirs, together ? "Right beside you" : distance(cachedDistance) + " to the " + wind);
                set(theirsDetail, coordinates(lat, lon) + "\n" + seen);
                caption = together ? "Together" : distance(cachedDistance) + "  ·  " + wind;
                if (together) bearing = Float.NaN;
            } else {
                set(theirs, coordinates(lat, lon));
                set(theirsDetail, seen + "\nShare your own position to see the distance between you.");
                caption = "Their position is known";
            }
        }
        rose.show(bearing, caption);

        if (!on) {
            set(mine, chosen && active ? "Sharing interrupted" : "Not sharing");
            set(mineDetail, "Your position is not being collected.");
        } else if (me == null) {
            set(mine, "Finding your position…");
            set(mineDetail, "Waiting for this phone's first fix. Indoors this can take a minute.");
        } else {
            set(mine, coordinates(me.getLatitude(), me.getLongitude()));
            String sent;
            if (Sync.isOwnUploaded(me)) sent = "sent to your companion " + ago(SystemClock.elapsedRealtime() - Sync.ownSentAt);
            else if (Sync.ownSentAt == 0) sent = "sending to your companion…";
            else sent = "sending new fix (last sent " + ago(SystemClock.elapsedRealtime() - Sync.ownSentAt) + ")";
            set(mineDetail, accuracy(me.hasAccuracy() ? me.getAccuracy() : -1) + "  ·  fixed " + ago(Sync.ageMs(me)) + "\n" + sent.substring(0, 1).toUpperCase(Locale.US) + sent.substring(1));
        }

        show(companionCard, hasPair); show(selfCard, active);   // unpaired: straight to the pairing buttons
        show(map, peer != null);
        show(share, active);
        set(share, on ? "Stop sharing" : chosen ? "Resume sharing" : "Begin sharing");
        enable(share, !busy && !(running && !chosen));   // wait for a Stop in progress to finish

        String host = serverHost(pairing.optString("server", ""));
        if (!pairingLoaded) set(pairInfo, "Checking saved pairing…");
        else if (!hasPair) set(pairInfo, "One of you creates the pair on your own server and sends an invitation. The other joins with it. Nobody else can be added.");
        else if (gone) set(pairInfo, "Forgetting removes the old pairing from this phone only.");
        else set(pairInfo, "Paired through " + host + (Sync.known ? (Sync.paired ? ". Both phones have joined." : ". Waiting for your companion to join.") : "."));
        show(create, pairingLoaded && !hasPair); show(join, pairingLoaded && !hasPair);
        show(invite, active && pairing.optInt("slot", -1) == 0 && !(Sync.known && Sync.paired));
        show(disconnect, active); show(forget, gone);
        for (Button each : pairButtons) enable(each, pairingLoaded && !busy);

        boolean always_on = Vault.alwaysOn(this);
        set(always, "Resume after restart: " + (always_on ? "on" : "off"));
        if (!always_on) set(alwaysNote, "Off: after this phone restarts, open Wayfarer and tap Resume sharing.");
        else if (!SharingService.hasBackgroundPermission(this)) set(alwaysNote, "Needs attention: set Location permission to \"Allow all the time\" in phone settings, or this cannot work.");
        else set(alwaysNote, "On: sharing starts again by itself after a restart, if it was on before.");
        set(precision, "Precision: " + (Vault.precise(this) ? "high (uses GPS)" : "battery saver"));

        scheduleRedraw(active, chosen, running, peer, peerAge);
    }

    // ---------------------------------------------------------------- Pairing

    private EditText field(LinearLayout parent, String label, String hint, boolean secret) {
        caps(parent, label);
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setContentDescription(label);
        input.setTextColor(INK);
        input.setTypeface(serifNormal);
        input.setSingleLine(true);
        input.setInputType(secret ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        parent.addView(input, new LinearLayout.LayoutParams(-1, -2));
        return input;
    }

    private LinearLayout fields() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(4), dp(24), 0);
        return box;
    }

    private void createDialog() {
        if (!resumed || !pairingLoaded || busy) return;
        LinearLayout box = fields();
        EditText server = field(box, "SERVER ADDRESS", "https://wayfarer.example.workers.dev", false);
        EditText key = field(box, "SERVER SETUP KEY", "From your server setup", true);
        showDialog(dialog("Create your pair", "Enter the address and setup key of your own Wayfarer server. Creating a pair shares nothing yet.")
            .setView(box).setNegativeButton("Cancel", null)
            .setPositiveButton("Create", (d, w) -> createPair(server.getText().toString(), key.getText().toString().trim(), false)));
    }

    private void createPair(String address, String setupKey, boolean replace) {
        run(() -> {
            String host = Api.server(this, address);
            JSONObject answer;
            try { answer = Api.request(host, "/pair", "POST", setupKey, new JSONObject().put("replace", replace)); }
            catch (Api.Failure failure) {
                if (failure.status != 409 || !failure.exists) throw failure;
                ui(() -> showDialog(dialog("Replace the existing pair?", "This server already holds a pair. Replacing it disconnects the phones that used it, and both of you must pair again.")
                    .setNegativeButton("Keep it", null).setPositiveButton("Replace", (d, w) -> createPair(address, setupKey, true))));
                return;
            }
            JSONObject fresh = new JSONObject().put("server", host).put("id", answer.getString("id")).put("device", answer.getString("device")).put("slot", 0).put("key", Vault.random());
            Vault.save(this, fresh);
            Sync.reset();
            String token = answer.getString("invite");
            ui(() -> { pairing = fresh; showInvitation(token); });
        });
    }

    private void freshInvitation() {
        run(() -> {
            String token = Api.device(pairing, "/invite", "POST", new JSONObject()).getString("invite");
            ui(() -> showInvitation(token));
        });
    }

    /** The invitation carries the server address, the one-use ticket, and the encryption key. */
    private void showInvitation(String token) {
        final String code;
        try {
            JSONObject content = new JSONObject().put("s", pairing.getString("server")).put("r", pairing.getString("id")).put("i", token).put("k", pairing.getString("key"));
            code = "WAY1." + Vault.encode(content.toString().getBytes("UTF-8"));
        } catch (Exception failed) { message("Could not prepare the invitation."); return; }
        AlertDialog shown = showDialog(dialog("Send this to your companion", "This invitation works once and expires in 15 minutes. It contains the key that protects your locations, so send it only to your one person, in a private chat.")
            .setNegativeButton("Close", null)
            .setNeutralButton("Copy", null)
            .setPositiveButton("Share", null));
        shown.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener(v -> {
            ClipData clip = ClipData.newPlainText("Wayfarer invitation", code);
            if (Build.VERSION.SDK_INT >= 33) { PersistableBundle extras = new PersistableBundle(); extras.putBoolean("android.content.extra.IS_SENSITIVE", true); clip.getDescription().setExtras(extras); }
            ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(clip);
            message("Invitation copied");
        });
        shown.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
            try { startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, code), "Send privately")); }
            catch (ActivityNotFoundException none) { message("No sharing app available. Tap Copy instead."); }
        });
    }

    private void joinDialog() {
        if (!resumed || !pairingLoaded || busy) return;
        LinearLayout box = fields();
        EditText input = field(box, "INVITATION", "WAY1…", false);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        try {   // if the invitation was just copied, fill it in
            ClipData clip = ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).getPrimaryClip();
            CharSequence copied = clip == null || clip.getItemCount() == 0 ? null : clip.getItemAt(0).coerceToText(this);
            if (copied != null && copied.length() < 5000) { Matcher found = INVITATION.matcher(copied); if (found.find()) input.setText(found.group()); }
        } catch (RuntimeException ignored) {}
        showDialog(dialog("Join your companion", "Paste the invitation your companion sent you. You will see which server it uses before anything is joined.")
            .setView(box).setNegativeButton("Cancel", null)
            .setPositiveButton("Review", (d, w) -> reviewInvitation(input.getText().toString())));
    }

    private void reviewInvitation(String pasted) {
        final String host, id, ticket, key;
        try {
            Matcher found = INVITATION.matcher(pasted);
            if (!found.find()) throw new Exception();
            JSONObject content = new JSONObject(new String(Vault.decode(found.group().substring(5)), "UTF-8"));
            host = Api.server(this, content.getString("s"));
            id = content.getString("r"); ticket = content.getString("i"); key = content.getString("k");
            if (!id.matches("[A-Za-z0-9_-]{22}") || !ticket.matches("[A-Za-z0-9_-]{43}") || Vault.decode(key).length != 32) throw new Exception();
        } catch (Exception invalid) { message("That is not a complete Wayfarer invitation. Copy the whole message and try again."); return; }
        showDialog(dialog("Join through this server?", host + "\n\nJoining shares nothing. Your location stays private until you choose Begin sharing.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Join", (d, w) -> run(() -> {
                JSONObject answer = Api.request(host, "/pair/" + id + "/join", "POST", ticket, new JSONObject());
                JSONObject fresh = new JSONObject().put("server", host).put("id", id).put("device", answer.getString("device")).put("slot", 1).put("key", key);
                Vault.save(this, fresh);
                Sync.reset();
                ui(() -> { pairing = fresh; message("Paired. Each of you can now choose to begin sharing."); lookUp(); });
            })));
    }

    private void disconnect() {
        if (!resumed || !pairingLoaded || busy) return;
        showDialog(dialog("Disconnect both phones?", "This deletes the pair and both latest positions from the server. To share again, you would both pair anew.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Disconnect", (d, w) -> {
                if (SharingService.running || Vault.enabled(this)) SharingService.stop(this);
                final JSONObject current = pairing;
                run(() -> {
                    try { Api.device(current, "", "DELETE", null); }
                    catch (Api.Failure failure) { if (failure.status != 404 && failure.status != 401) throw failure; }   // already gone is fine
                    Vault.forget(this);
                    Sync.reset();
                    ui(() -> { pairing = new JSONObject(); message("The pair is disconnected."); });
                });
            }));
    }

    private void forgetPair() {
        if (!resumed || !pairingLoaded || busy) return;
        if (SharingService.running || Vault.enabled(this)) SharingService.stop(this);
        Vault.forget(this);
        Sync.reset();
        pairing = new JSONObject();
        render();
    }

    // ---------------------------------------------------------------- Sharing

    private void toggleSharing() {
        if (busy || !pairingLoaded) return;
        if (Vault.enabled(this) && SharingService.running) { SharingService.stop(this); render(); return; }
        if (Vault.enabled(this)) { beginSharing(); return; }   // resuming what was already agreed to
        showDialog(dialog("Share your location continuously?", "Your companion will see where this phone is, updated about once a minute, even while Wayfarer is closed or the screen is off. "
            + "A notification stays visible the whole time and has a Stop button. This uses some battery. Android can still pause it; the app then says so.")
            .setNegativeButton("Not now", null)
            .setPositiveButton("I agree, begin", (d, w) -> beginSharing()));
    }

    private boolean notificationsVisible() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = manager.getNotificationChannel("sharing");
        return manager.areNotificationsEnabled() && (channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE);
    }

    private void beginSharing() {
        if (!SharingService.hasLocationPermission(this)) { requestPermissions(new String[] { Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION }, REQUEST_LOCATION); return; }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) { requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, REQUEST_NOTIFICATIONS); return; }
        if (!notificationsVisible()) { message("Allow Wayfarer's notifications in phone settings first. Sharing must always be visible."); return; }
        Vault.enabled(this, true);
        try { SharingService.start(this); }
        catch (RuntimeException refused) { Vault.enabled(this, false); message("Android would not start sharing. Check the Location permission and try again."); }
        render();
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == REQUEST_LOCATION) {
            if (!SharingService.hasLocationPermission(this)) { settingUpAlwaysOn = false; message("Wayfarer needs the Location permission to share where you are."); }
            else if (settingUpAlwaysOn) continueAlwaysOn();
            else beginSharing();
        } else if (request == REQUEST_NOTIFICATIONS) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) beginSharing();
            else message("Allow Wayfarer's notifications in phone settings first. Sharing must always be visible.");
        } else if (request == REQUEST_BACKGROUND) {
            if (SharingService.hasBackgroundPermission(this)) continueAlwaysOn();
            else { settingUpAlwaysOn = false; message("Choose \"Allow all the time\" under Permissions > Location, then switch this on again."); openAppSettings(); }
        }
    }

    // ---------------------------------------------------------------- Keeping watch

    private void toggleAlwaysOn() {
        if (Vault.alwaysOn(this)) { Vault.alwaysOn(this, false); render(); return; }
        showDialog(dialog("Resume after a restart?", "With this on, sharing starts again by itself after this phone restarts or Wayfarer is updated, if you were sharing before. "
            + "Android only allows that with the Location permission \"Allow all the time\", and it is most dependable when battery saving is switched off for Wayfarer. "
            + "You will be asked for both next. The notification still shows whenever sharing is on.")
            .setNegativeButton("Not now", null)
            .setPositiveButton("Continue", (d, w) -> { settingUpAlwaysOn = true; continueAlwaysOn(); }));
    }

    private void continueAlwaysOn() {
        if (!SharingService.hasLocationPermission(this)) { requestPermissions(new String[] { Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION }, REQUEST_LOCATION); return; }
        if (!SharingService.hasBackgroundPermission(this)) { requestPermissions(new String[] { Manifest.permission.ACCESS_BACKGROUND_LOCATION }, REQUEST_BACKGROUND); return; }
        settingUpAlwaysOn = false;
        Vault.alwaysOn(this, true);
        render();
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (!power.isIgnoringBatteryOptimizations(getPackageName())) {
            try { startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()))); }
            catch (ActivityNotFoundException | SecurityException unavailable) { message("Also allow background activity for Wayfarer in your phone's battery settings."); }
        }
    }

    private void togglePrecision() {
        Vault.precise(this, !Vault.precise(this));
        if (SharingService.running) { try { startService(new Intent(this, SharingService.class).setAction(SharingService.RECONFIGURE)); } catch (RuntimeException ignored) {} }
        render();
    }

    private void openAppSettings() {
        try { startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()))); } catch (ActivityNotFoundException ignored) {}
    }

    private void openMap() {
        Sync.PeerSnapshot snap = Sync.snapshot;
        JSONObject peer = snap == null ? null : snap.location;
        if (peer == null) return;
        String position = peer.optDouble("lat") + "," + peer.optDouble("lon");
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("geo:" + position + "?q=" + Uri.encode(position + "(Companion)")))); }
        catch (ActivityNotFoundException none) { message("Install a map app to open this position."); }
    }

    // ---------------------------------------------------------------- Drawn ornaments

    /** A thin rule with a diamond at its centre, like a printer's flourish. */
    private final class Flourish extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path diamond = new Path();
        Flourish() { super(MainActivity.this); }
        @Override protected void onDraw(Canvas canvas) {
            float x = getWidth() / 2f, y = getHeight() / 2f, half = Math.min(getWidth() * .32f, dp(120)), d = dp(4);
            paint.setColor(SEPIA);
            paint.setStrokeWidth(dp(1));
            canvas.drawLine(x - half, y, x - d * 2.2f, y, paint);
            canvas.drawLine(x + d * 2.2f, y, x + half, y, paint);
            paint.setColor(BRASS);
            diamond.rewind();
            diamond.moveTo(x, y - d); diamond.lineTo(x + d, y); diamond.lineTo(x, y + d); diamond.lineTo(x - d, y); diamond.close();
            canvas.drawPath(diamond, paint);
            canvas.drawCircle(x - half, y, dp(1.5f), paint);
            canvas.drawCircle(x + half, y, dp(1.5f), paint);
        }
    }

    /** A north-up compass rose. A green needle points from you towards your companion. */
    private final class CompassRose extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private float bearing = Float.NaN;
        private String caption = "";

        private final float[] sine = new float[72], cosine = new float[72];

        CompassRose() {
            super(MainActivity.this);
            for (int i = 0; i < sine.length; i++) {
                double radians = Math.toRadians(i * 5);
                sine[i] = (float) Math.sin(radians);
                cosine[i] = (float) Math.cos(radians);
            }
        }

        void show(float newBearing, String newCaption) {
            boolean same = (Float.isNaN(newBearing) ? Float.isNaN(bearing) : Math.abs(newBearing - bearing) < .5f) && newCaption.equals(caption);
            if (same) return;
            bearing = newBearing;
            caption = newCaption;
            setContentDescription(Float.isNaN(bearing) ? "Compass rose. " + caption : "Compass rose. Your companion is " + caption);
            invalidate();
        }

        private float px(float cx, float radius, int degrees) { return cx + sine[(degrees + 360) % 360 / 5] * radius; }
        private float py(float cy, float radius, int degrees) { return cy - cosine[(degrees + 360) % 360 / 5] * radius; }

        /** One point of the rose: a dark half and a light half, as on old charts. */
        private void point(Canvas canvas, float cx, float cy, float length, int angle, int dark) {
            float shoulder = length * .2f;
            for (int side = -1; side <= 1; side += 2) {
                path.rewind();
                path.moveTo(cx, cy);
                path.lineTo(px(cx, length, angle), py(cy, length, angle));
                path.lineTo(px(cx, shoulder, angle + side * 45), py(cy, shoulder, angle + side * 45));
                path.close();
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(side < 0 ? dark : CARD);
                canvas.drawPath(path, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(dp(.8f));
                paint.setColor(dark);
                canvas.drawPath(path, paint);
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            float letters = dp(26), footer = dp(40);
            float radius = Math.min(getWidth() / 2f - dp(34), (getHeight() - 2 * letters - footer) / 2f);
            if (radius <= 0) return;
            float cx = getWidth() / 2f, cy = letters + radius;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(CARD);
            canvas.drawCircle(cx, cy, radius, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(BRASS);
            paint.setStrokeWidth(dp(1.6f));
            canvas.drawCircle(cx, cy, radius, paint);
            paint.setColor(SEPIA);
            paint.setStrokeWidth(dp(.8f));
            canvas.drawCircle(cx, cy, radius - dp(4), paint);
            canvas.drawCircle(cx, cy, radius * .78f, paint);
            for (int degrees = 0; degrees < 360; degrees += 5) {
                float tick = degrees % 45 == 0 ? dp(13) : degrees % 15 == 0 ? dp(9) : dp(5);
                paint.setColor(degrees % 15 == 0 ? BRASS : SEPIA);
                canvas.drawLine(px(cx, radius - dp(4), degrees), py(cy, radius - dp(4), degrees), px(cx, radius - dp(4) - tick, degrees), py(cy, radius - dp(4) - tick, degrees), paint);
            }
            for (int angle = 45; angle < 360; angle += 90) point(canvas, cx, cy, radius * .44f, angle, BRASS);
            for (int angle = 0; angle < 360; angle += 90) point(canvas, cx, cy, radius * .70f, angle, INK);

            paint.setStyle(Paint.Style.FILL);
            paint.setTypeface(serifBold);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setColor(INK);
            paint.setTextSize(dp(17));
            canvas.drawText("N", cx, cy - radius - dp(8), paint);
            paint.setColor(BRASS);
            paint.setTextSize(dp(14));
            canvas.drawText("S", cx, cy + radius + dp(19), paint);
            canvas.drawText("E", cx + radius + dp(16), cy + dp(5), paint);
            canvas.drawText("W", cx - radius - dp(17), cy + dp(5), paint);

            if (!Float.isNaN(bearing)) {
                float reach = radius * .78f;
                double radians = Math.toRadians(bearing);
                float tipX = cx + reach * (float) Math.sin(radians);
                float tipY = cy - reach * (float) Math.cos(radians);
                paint.setColor(GREEN);
                paint.setStrokeWidth(dp(2.6f));
                canvas.drawLine(cx, cy, tipX, tipY, paint);
                paint.setColor(CARD);
                canvas.drawCircle(tipX, tipY, dp(9), paint);
                paint.setColor(GREEN);
                canvas.drawCircle(tipX, tipY, dp(6.5f), paint);
            }
            paint.setColor(BRASS);
            canvas.drawCircle(cx, cy, dp(5), paint);
            paint.setColor(CARD);
            canvas.drawCircle(cx, cy, dp(2), paint);

            boolean found = !Float.isNaN(bearing) || caption.equals("Together");
            paint.setTypeface(found ? serifBold : serifItalic);
            paint.setColor(found ? GREEN : BRASS);
            paint.setTextSize(dp(found ? 18 : 15));
            canvas.drawText(caption, cx, getHeight() - dp(8), paint);
        }
    }
}
