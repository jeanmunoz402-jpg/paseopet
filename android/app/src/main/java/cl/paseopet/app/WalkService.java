package cl.paseopet.app;

import android.Manifest;
import android.app.Notification;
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
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;

/** Servicio en primer plano: GPS nativo del teléfono. Entrega cada punto a la web en vivo
 *  (antes de pasear y durante el paseo) y lo guarda aunque la pantalla esté apagada. */
public class WalkService extends Service implements LocationListener {
    static volatile boolean walking = false;
    static volatile boolean warm = false;
    private boolean listening = false;
    static WalkService inst;
    static String petName = "tu perro";
    static final ArrayList<double[]> PTS = new ArrayList<>();
    /** Distancia medida por el propio teléfono (mismos filtros que la app), para mostrarla en la notificación. */
    static double distM = 0;
    private static double[] lastP = null;
    private static long walkStart = 0;
    private long notifAt = 0;
    private LocationManager lm;
    private PowerManager.WakeLock cpu;

    static boolean hasFine(Context c) {
        return Build.VERSION.SDK_INT < 23 || c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }
    static boolean hasCoarse(Context c) {
        return Build.VERSION.SDK_INT < 23 || c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }
    /** Algún permiso de ubicación (preciso o aproximado). */
    static boolean hasLoc(Context c) { return hasFine(c) || hasCoarse(c); }

    /** La web pide GPS antes de pasear (pantalla Pasear): enciende o apaga la escucha. */
    static void setWarm(Context c, boolean on) {
        warm = on;
        WalkService s = inst;
        if (s != null) s.listen();
        else if (on) ensure(c);
    }

    /** Se llama al abrir la app (en primer plano), así el servicio puede iniciar sin restricciones. */
    static void ensure(Context c) {
        if (inst != null || !hasLoc(c)) return;
        try {
            Intent i = new Intent(c, WalkService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
        } catch (Exception ignored) {}
    }

    static void stopIdle() {
        if (inst != null && !walking) inst.stopSelf();
    }

    static void setWalking(Context c, boolean on, String name) {
        if (name != null && !name.isEmpty()) petName = name;
        WalkService s = inst;
        if (s != null) { s.toggle(on); return; }
        // El servicio no estaba corriendo (el sistema lo cerró o faltaba el permiso al abrir):
        // se marca el paseo y se vuelve a iniciar, así igual graba con la pantalla apagada.
        if (on) {
            walking = true;
            resetWalk();
            ensure(c);
        } else {
            walking = false;
        }
    }

    private static void resetWalk() {
        synchronized (PTS) { PTS.clear(); }
        distM = 0;
        lastP = null;
        walkStart = System.currentTimeMillis();
    }

    static boolean batteryFree(Context c) {
        try {
            if (Build.VERSION.SDK_INT < 23) return true;
            PowerManager pm = (PowerManager) c.getSystemService(POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(c.getPackageName());
        } catch (Exception e) { return true; }
    }

    static String pointsSince(long since) {
        try {
            JSONArray arr = new JSONArray();
            synchronized (PTS) {
                for (double[] p : PTS) {
                    if ((long) p[3] > since) {
                        JSONArray q = new JSONArray();
                        q.put(p[0]); q.put(p[1]); q.put(p[2]); q.put((long) p[3]);
                        arr.put(q);
                    }
                }
            }
            JSONObject o = new JSONObject();
            o.put("t", "pts");
            o.put("pts", arr);
            return o.toString();
        } catch (Exception e) {
            return "{\"t\":\"pts\",\"pts\":[]}";
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        inst = this;
        lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        goForeground();
        listen();
    }

    /** Escucha el GPS real (satélites) y, para el primer punto, la red; solo mientras se necesita. */
    private void listen() {
        boolean want = (walking || warm) && hasLoc(this);
        try {
            if (want && !listening) {
                boolean any = false;
                if (hasFine(this) && lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0f, this, Looper.getMainLooper());
                    any = true;
                }
                if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 3000, 0f, this, Looper.getMainLooper());
                    any = true;
                }
                listening = any;
                holdCpu(walking);
                if (any) {
                    Location best = null;
                    for (String pr : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                        try {
                            Location l = lm.getLastKnownLocation(pr);
                            if (l != null && System.currentTimeMillis() - l.getTime() < 60000 && (best == null || l.getAccuracy() < best.getAccuracy())) best = l;
                        } catch (SecurityException | IllegalArgumentException ignored) {}
                    }
                    if (best != null) push(best);
                }
            } else if (!want && listening) {
                lm.removeUpdates(this);
                listening = false;
            }
            if (listening) holdCpu(walking);
        } catch (SecurityException | IllegalArgumentException e) {
            listening = false;
        }
    }

    private void holdCpu(boolean on) {
        try {
            if (on) {
                if (cpu == null) {
                    PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                    cpu = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PaseoPet:paseo");
                    cpu.setReferenceCounted(false);
                }
                if (!cpu.isHeld()) cpu.acquire(4 * 60 * 60 * 1000L);
            } else if (cpu != null && cpu.isHeld()) {
                cpu.release();
            }
        } catch (Exception ignored) {}
    }

    private void push(Location l) {
        try {
            JSONObject o = new JSONObject();
            o.put("t", "fix");
            o.put("lat", l.getLatitude());
            o.put("lng", l.getLongitude());
            o.put("acc", l.hasAccuracy() ? l.getAccuracy() : 30);
            o.put("ts", l.getTime());
            o.put("p", l.getProvider());
            if (l.hasSpeed()) o.put("v", l.getSpeed());
            Bridge.reply(o.toString());
        } catch (Exception ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_NOT_STICKY;
    }

    private Notification build() {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, walking ? "paseo" : "listo")
                : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_stat).setOngoing(true).setContentIntent(openApp(this))
         .setContentTitle(walking ? "Paseo en curso con " + petName : "PaseoPet está abierto")
         .setContentText(walking ? "El GPS sigue grabando aunque apagues la pantalla." : "Listo para pasear.");
        if (walking) {
            b.setUsesChronometer(true).setWhen(walkStart > 0 ? walkStart : System.currentTimeMillis());
            b.setContentText(String.format(java.util.Locale.US, "%.2f km", distM / 1000).replace('.', ',') + " · sigue grabando con la pantalla apagada");
            b.setOnlyAlertOnce(true);
        }
        return b.build();
    }

    private void goForeground() {
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(7, build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            else startForeground(7, build());
        } catch (Exception e) {
            inst = null;
            stopSelf();
        }
    }

    private void toggle(boolean on) {
        if (on == walking) return;
        walking = on;
        if (on) resetWalk();
        listen();
        if (!on) holdCpu(false);
        goForeground();
    }

    /** Suma la distancia con los mismos filtros de la app: precisión ≤ 50 m, sin saltos de más de 12 m/s. */
    private void addDist(Location l) {
        if (l.hasAccuracy() && l.getAccuracy() > 50) return;
        double[] p = {l.getLatitude(), l.getLongitude(), l.getTime()};
        if (lastP == null) { lastP = p; return; }
        float[] r = new float[1];
        Location.distanceBetween(lastP[0], lastP[1], p[0], p[1], r);
        double dt = (p[2] - lastP[2]) / 1000.0;
        if (dt <= 0) return;
        if (r[0] / dt > 12) return;
        if (r[0] < 3) return;
        distM += r[0];
        lastP = p;
        long now = SystemClock.elapsedRealtime();
        if (now - notifAt > 15000) {
            notifAt = now;
            try {
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null) nm.notify(7, build());
            } catch (Exception ignored) {}
        }
    }

    @Override
    public void onLocationChanged(Location l) {
        if (walking) {
            synchronized (PTS) {
                if (PTS.size() < 30000) PTS.add(new double[]{l.getLatitude(), l.getLongitude(), l.hasAccuracy() ? l.getAccuracy() : 30, l.getTime()});
            }
            addDist(l);
        }
        push(l);
    }

    @Override public void onStatusChanged(String p, int s, Bundle e) {}
    @Override public void onProviderEnabled(String p) {}
    @Override public void onProviderDisabled(String p) {}

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        warm = false;
        if (!walking) stopSelf();
    }

    @Override
    public void onDestroy() {
        try { lm.removeUpdates(this); } catch (Exception ignored) {}
        listening = false;
        holdCpu(false);
        walking = false;
        if (inst == this) inst = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    static PendingIntent openApp(Context c) {
        Intent i = c.getPackageManager().getLaunchIntentForPackage(c.getPackageName());
        if (i == null) i = new Intent(c, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        return PendingIntent.getActivity(c, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
