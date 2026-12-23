package com.byd.guard;

import android.content.Context;
import android.content.SharedPreferences;
import android.location.Location;
import android.location.LocationManager;

public final class LocationAnchor {
    public static final String KEY_AT = "anchor_at";
    public static final String KEY_LAT = "anchor_lat";
    public static final String KEY_LON = "anchor_lon";
    public static final long MAX_AGE_MS = 2592000000L;
    public static final float NEAR_ANCHOR_M = 150.0f;
    public static final String PREFS = "guard_prefs";

    public static final class Anchor {
        public long at;
        public double lat;
        public double lon;
    }

    private LocationAnchor() {
    }

    public static void recordAsync(final Context context, final String str) {
        Thread thread = new Thread(new Runnable() {@Override // java.lang.Runnable
            public void run() {
                try {
                    LocationAnchor.record(context, str);
                } catch (Throwable th) {
                    Trace.w("anchor skip: error " + th + " (" + str + ")");
                }
            }
        }, "guard-anchor-record");
        thread.setDaemon(true);
        thread.start();
    }

    
    public static void record(Context context, String str) {
        Location locationLastKnown = lastKnown(context);
        if (locationLastKnown == null) {
            Trace.i("anchor skip: no location (" + str + ")");
            return;
        }
        boolean zCommit = context.getSharedPreferences("guard_prefs", 0).edit().putString(KEY_LAT, Double.toString(locationLastKnown.getLatitude())).putString(KEY_LON, Double.toString(locationLastKnown.getLongitude())).putLong(KEY_AT, System.currentTimeMillis()).commit();
        StringBuilder sb = new StringBuilder("anchor saved (");
        sb.append(str);
        sb.append(") lat=");
        sb.append(locationLastKnown.getLatitude());
        sb.append(" lon=");
        sb.append(locationLastKnown.getLongitude());
        sb.append(" provider=");
        sb.append(locationLastKnown.getProvider());
        sb.append(" ageMs=");
        sb.append(locationLastKnown.getTime() <= 0 ? "?" : Long.valueOf(System.currentTimeMillis() - locationLastKnown.getTime()));
        sb.append(" commit=");
        sb.append(zCommit);
        Trace.i(sb.toString());
    }

    public static Anchor load(Context context) {
        try {
            SharedPreferences sharedPreferences = context.getSharedPreferences("guard_prefs", 0);
            String string = sharedPreferences.getString(KEY_LAT, null);
            String string2 = sharedPreferences.getString(KEY_LON, null);
            long j = sharedPreferences.getLong(KEY_AT, 0L);
            if (string != null && string2 != null && j > 0) {
                Anchor anchor = new Anchor();
                anchor.lat = Double.parseDouble(string);
                anchor.lon = Double.parseDouble(string2);
                anchor.at = j;
                if (anchor.lat >= -90.0d && anchor.lat <= 90.0d && anchor.lon >= -180.0d && anchor.lon <= 180.0d) {
                    return anchor;
                }
            }
            return null;
        } catch (Throwable th) {
            Trace.w("anchor load failed: " + th);
            return null;
        }
    }

    public static boolean shouldPreheat(Context context, String str) {
        Anchor anchorLoad = load(context);
        if (anchorLoad == null) {
            Trace.i("anchor gate: no anchor, fallback (" + str + ")");
            return false;
        }
        long jCurrentTimeMillis = System.currentTimeMillis() - anchorLoad.at;
        if (jCurrentTimeMillis < -2592000000L || jCurrentTimeMillis > MAX_AGE_MS) {
            Trace.i("anchor gate: anchor too old " + (jCurrentTimeMillis / 86400000) + "d, fallback (" + str + ")");
            return false;
        }
        Location locationLastKnown = lastKnown(context);
        if (locationLastKnown == null) {
            Trace.i("anchor skip: no location (gate " + str + ")");
            return false;
        }
        float[] fArr = new float[1];
        Location.distanceBetween(anchorLoad.lat, anchorLoad.lon, locationLastKnown.getLatitude(), locationLastKnown.getLongitude(), fArr);
        boolean z = fArr[0] <= 150.0f;
        StringBuilder sb = new StringBuilder("anchor gate: dist=");
        sb.append(Math.round(fArr[0]));
        sb.append("m ageH=");
        sb.append(jCurrentTimeMillis / 3600000);
        sb.append(" (limit ");
        sb.append(Math.round(150.0f));
        sb.append("m) -> ");
        sb.append(z ? "preheat" : "fallback");
        sb.append(" (");
        sb.append(str);
        sb.append(")");
        Trace.i(sb.toString());
        return z;
    }

    private static Location lastKnown(Context context) {
        try {
            if (context.checkSelfPermission("android.permission.ACCESS_FINE_LOCATION") != 0) {
                Trace.i("anchor skip: no location permission");
                return null;
            }
            LocationManager locationManager = (LocationManager) context.getSystemService("location");
            if (locationManager == null) {
                return null;
            }
            Location locationTryProvider = tryProvider(locationManager, "gps");
            return locationTryProvider != null ? locationTryProvider : tryProvider(locationManager, "network");
        } catch (Throwable th) {
            Trace.w("anchor skip: lastKnown threw " + th);
            return null;
        }
    }

    private static Location tryProvider(LocationManager locationManager, String str) {
        try {
            return locationManager.getLastKnownLocation(str);
        } catch (Throwable th) {
            Trace.w("anchor skip: " + str + " " + th);
            return null;
        }
    }
}
