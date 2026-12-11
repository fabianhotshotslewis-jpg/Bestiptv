package com.fabianlewis.islandview;

import android.content.Intent;
import androidx.activity.result.ActivityResult;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;

/** Opens the full-screen ExoPlayer and reports back where playback stopped. */
@CapacitorPlugin(name = "NativePlayer")
public class NativePlayerPlugin extends Plugin {

    @PluginMethod
    public void play(PluginCall call) {
        JSArray items = call.getArray("items");
        if (items == null || items.length() == 0) {
            call.reject("Nothing to play");
            return;
        }
        Intent i = new Intent(getContext(), PlayerActivity.class);
        i.putExtra("items", items.toString());
        i.putExtra("index", call.getInt("index", 0));
        i.putExtra("live", call.getBoolean("live", false));
        Double start = call.getDouble("startPosition", 0.0);
        i.putExtra("start", start == null ? 0L : start.longValue());
        startActivityForResult(call, i, "onPlayerResult");
    }

    @ActivityCallback
    private void onPlayerResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        JSObject r = new JSObject();
        Intent d = result.getData();
        if (d != null) {
            r.put("position", d.getLongExtra("position", 0));
            r.put("duration", d.getLongExtra("duration", 0));
            r.put("ended", d.getBooleanExtra("ended", false));
            r.put("index", d.getIntExtra("index", 0));
            String err = d.getStringExtra("error");
            if (err != null) r.put("error", err);
        }
        call.resolve(r);
    }
}
