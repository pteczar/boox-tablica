package pl.teczar.onyxspike;

import android.app.Application;
import android.content.Context;
import android.os.Build;
import android.util.Log;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

/**
 * Bypass blokady ukrytych API (android.onyx.ViewUpdateHelper), bez ktorej SDK Onyxa
 * melduje sukces, ale nigdy nie dostarcza zdarzen rysika.
 * MUSI wykonac sie przed inicializacja SDK (attachBaseContext).
 */
public class SpikeApp extends Application {
    private static final String TAG = "ONYXSPIKE";

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        try {
            boolean ok = HiddenApiBypass.addHiddenApiExemptions("");
            Log.i(TAG, "APP_BYPASS ok=" + ok + " sdk=" + Build.VERSION.SDK_INT);
        } catch (Throwable t) {
            Log.e(TAG, "APP_BYPASS FAIL", t);
        }
    }
}
