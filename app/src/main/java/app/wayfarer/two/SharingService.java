package app.wayfarer.two;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/**
 * Shares this phone's location while the person has chosen to. It runs as a visible foreground
 * service with a Stop button in its notification, so sharing is never hidden.
 *
 * Every new fix is uploaded straight away, under a short wake lock: with the screen off the
 * phone is only awake for the instant a fix arrives, so a free-running timer alone would stall.
 */
public final class SharingService extends Service implements LocationListener {
    static final String STOP = "app.wayfarer.two.STOP", SYNC = "app.wayfarer.two.SYNC", RECONFIGURE = "app.wayfarer.two.RECONFIGURE";
    private static final long INTERVAL = 60_000;
    static volatile boolean running;
    static volatile String status = "";

    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicBoolean queued = new AtomicBoolean();
    private LocationManager locations;
    private PowerManager.WakeLock wake;
    private JSONObject pairing;
    private boolean started, ticking;
    private int session;
    private volatile boolean stopping;

    static boolean hasLocationPermission(Context c) {
        return c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            || c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    /** Android lets a location service start without the app on screen only with "Allow all the time". */
    static boolean hasBackgroundPermission(Context c) {
        return hasLocationPermission(c) && (Build.VERSION.SDK_INT < 29 || c.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED);
    }

    /** Callers must hold the location permission; from the background, the background permission too. */
    static void start(Context c) { c.startForegroundService(new Intent(c, SharingService.class)); }

    static void stop(Context c) {
        Vault.enabled(c, false);
        // Delivered even when the service had died, so the server copy is still withdrawn.
        try { c.startService(new Intent(c, SharingService.class).setAction(STOP)); } catch (RuntimeException ignored) {}
    }

    @Override public void onCreate() {
        super.onCreate();
        locations = (LocationManager) getSystemService(LOCATION_SERVICE);
        wake = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Wayfarer:upload");
        wake.setReferenceCounted(false);
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        String action = intent == null ? null : intent.getAction();
        if (STOP.equals(action)) { stopSharing(); return START_NOT_STICKY; }
        if (SYNC.equals(action) || RECONFIGURE.equals(action)) {
            if (!started) { stopSelf(); return START_NOT_STICKY; }
            if (RECONFIGURE.equals(action)) listen();
            requestSync();
            return START_STICKY;
        }
        if (started && !stopping) return START_STICKY;
        // A service started with startForegroundService must show its notification before anything
        // else, even if it is about to stop.
        try {
            Notification notification = notification();
            if (Build.VERSION.SDK_INT >= 29) startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            else startForeground(1, notification);
        } catch (RuntimeException refused) {
            // Android refused a background start (no "Allow all the time"). Sharing stays chosen;
            // the app shows it as interrupted until it is opened again.
            status = "Android paused sharing. Open Wayfarer to resume.";
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            pairing = Vault.load(this);
            if (!Vault.enabled(this) || !pairing.has("device") || Vault.gone(this) || !hasLocationPermission(this)) throw new IllegalStateException();
        } catch (Exception notReady) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        session++;   // a Stop that is still finishing must not shut this new session down
        started = true;
        running = true;
        stopping = false;
        status = "Waiting for a first fix";
        listen();
        // Also runs without a new fix: it fetches the companion and retries a failed upload.
        if (!ticking) { ticking = true; worker.scheduleWithFixedDelay(this::requestSync, 0, INTERVAL, TimeUnit.MILLISECONDS); }
        else requestSync();
        return START_STICKY;
    }

    private Notification notification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager.getNotificationChannel("sharing") == null) {
            NotificationChannel channel = new NotificationChannel("sharing", "Location sharing", NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
        }
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, SharingService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        int icon = getResources().getIdentifier("ic_stat_compass", "drawable", getPackageName());
        return new Notification.Builder(this, "sharing")
            .setSmallIcon(icon)
            .setContentTitle("Sharing your location")
            .setContentText("With your companion only. Tap to open Wayfarer.")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(new Notification.Action.Builder(icon, "Stop sharing", stop).build())
            .build();
    }

    /** (Re)registers for location updates with the current precision choice. */
    private void listen() {
        locations.removeUpdates(this);
        boolean fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean precise = fine && Vault.precise(this);
        boolean registered = false;
        try {
            if (Build.VERSION.SDK_INT >= 31 && locations.hasProvider(LocationManager.FUSED_PROVIDER)) {
                android.location.LocationRequest request = new android.location.LocationRequest.Builder(INTERVAL)
                    .setQuality(precise ? android.location.LocationRequest.QUALITY_HIGH_ACCURACY : android.location.LocationRequest.QUALITY_BALANCED_POWER_ACCURACY)
                    .setMinUpdateIntervalMillis(INTERVAL / 2)
                    .setMaxUpdateDelayMillis(0)   // deliver each fix at once instead of in batches
                    .build();
                locations.requestLocationUpdates(LocationManager.FUSED_PROVIDER, request, getMainExecutor(), this);
                registered = true;
            } else {
                if (precise && locations.getAllProviders().contains(LocationManager.GPS_PROVIDER)) { locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, INTERVAL, 0, this, Looper.getMainLooper()); registered = true; }
                if (locations.getAllProviders().contains(LocationManager.NETWORK_PROVIDER)) { locations.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, INTERVAL, 0, this, Looper.getMainLooper()); registered = true; }
            }
        } catch (RuntimeException denied) { registered = false; }
        if (!registered) status = "No location source available. Check this phone's Location setting.";
    }

    @Override public void onLocationChanged(Location fix) {
        if (stopping || !Vault.enabled(this)) return;
        Location current = Sync.own;
        // With two sources (older Android), keep a recent GPS fix over a rougher network one.
        boolean better = current == null || Sync.ageMs(current) > 2 * INTERVAL || !current.hasAccuracy() || !fix.hasAccuracy() || fix.getAccuracy() <= current.getAccuracy() * 1.5f;
        if (!better) return;
        Sync.own = new Location(fix);
        requestSync();
    }

    @Override public void onProviderDisabled(String provider) { if (!isLocationOn()) status = "Location is switched off on this phone."; }
    @Override public void onProviderEnabled(String provider) { status = "Waiting for a fresh fix"; }
    @Override public void onStatusChanged(String provider, int state, Bundle extras) {}

    private boolean isLocationOn() { return Build.VERSION.SDK_INT < 28 || locations.isLocationEnabled(); }

    private void requestSync() {
        if (stopping || !queued.compareAndSet(false, true)) return;
        try { wake.acquire(30_000); } catch (RuntimeException ignored) {}
        try { worker.execute(this::sync); } catch (RuntimeException shutDown) { queued.set(false); release(); }
    }

    private void release() { try { if (wake.isHeld()) wake.release(); } catch (RuntimeException ignored) {} }

    private void sync() {
        queued.set(false);
        try {
            if (stopping || !Vault.enabled(this)) return;
            Sync.exchange(this, pairing, true);
            if (!isLocationOn()) status = "Location is switched off on this phone.";
            else status = Sync.own == null ? "Waiting for a first fix" : "Sharing with your companion";
        } catch (Sync.Gone gone) {
            main.post(this::stopSharing);
        } catch (Exception failed) {
            if (!stopping) status = Sync.problem != null ? "Sharing. " + Sync.problem : "Sharing, but the server could not be reached. Retrying.";
        } finally { release(); }
    }

    private void stopSharing() {
        if (stopping) return;
        stopping = true;
        final int ending = session;
        Vault.enabled(this, false);
        locations.removeUpdates(this);
        status = "";
        if (started) stopForeground(STOP_FOREGROUND_REMOVE);
        // Queued behind any upload already in flight; sequence numbers make the order stick.
        try {
            worker.execute(() -> {
                try {
                    JSONObject current = pairing != null ? pairing : Vault.load(this);
                    if (current.has("device") && !Vault.gone(this)) Sync.withdraw(this, current);
                    else Sync.own = null;
                } catch (Exception ignored) {
                } finally { main.post(() -> { if (session == ending && stopping) stopSelf(); }); }
            });
        } catch (RuntimeException shutDown) { stopSelf(); }
    }

    @Override public void onDestroy() {
        running = false;
        stopping = true;
        locations.removeUpdates(this);
        worker.shutdown();
        release();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
