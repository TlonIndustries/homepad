package app.homepad;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Only save and launch exported MAIN/LAUNCHER activities selected by the user. */
final class Shortcuts {
    record App(ComponentName component, String label, Drawable icon) {}

    private final Activity activity;
    private final SharedPreferences prefs;
    private final PackageManager pm;

    Shortcuts(Activity activity) {
        this.activity = activity;
        prefs = activity.getSharedPreferences("shortcuts", Context.MODE_PRIVATE);
        pm = activity.getPackageManager();
    }

    private Map<String, ResolveInfo> installed() {
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Map<String, ResolveInfo> result = new LinkedHashMap<>();
        for (ResolveInfo info : pm.queryIntentActivities(intent, 0)) {
            if (!info.activityInfo.exported || activity.getPackageName().equals(info.activityInfo.packageName))
                continue;
            ComponentName component = new ComponentName(info.activityInfo.packageName, info.activityInfo.name);
            result.put(component.flattenToString(), info);
        }
        return result;
    }

    private Set<String> saved() {
        Set<String> keys = new LinkedHashSet<>();
        for (String key : prefs.getString("order", "").split("\n")) {
            if (!key.isEmpty()) keys.add(key);
        }
        return keys;
    }

    List<App> favorites() {
        List<App> apps = new ArrayList<>();
        Set<String> keys = saved();
        if (keys.isEmpty()) return apps;
        Map<String, ResolveInfo> available = installed();
        for (String key : keys) {
            ResolveInfo info = available.get(key);
            if (info != null) apps.add(new App(ComponentName.unflattenFromString(key),
                    info.loadLabel(pm).toString(), info.loadIcon(pm)));
        }
        return apps;
    }

    AlertDialog picker(Runnable changed) {
        Map<String, ResolveInfo> available = installed();
        Set<String> chosen = saved();
        chosen.retainAll(available.keySet());
        List<String> keys = new ArrayList<>(available.keySet());
        Map<String, String> labels = new LinkedHashMap<>();
        for (String key : keys) labels.put(key, available.get(key).loadLabel(pm).toString());
        keys.sort(Comparator.comparing(labels::get, String.CASE_INSENSITIVE_ORDER));
        String[] names = new String[keys.size()];
        boolean[] checked = new boolean[keys.size()];
        for (int i = 0; i < keys.size(); i++) {
            names[i] = labels.get(keys.get(i));
            checked[i] = chosen.contains(keys.get(i));
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity).setTitle("Apps on this device")
                .setNegativeButton("Cancel", null);
        if (keys.isEmpty()) return builder.setMessage("No launchable apps found.").show();
        return builder.setMultiChoiceItems(names, checked, (dialog, index, enabled) -> {
            if (enabled) chosen.add(keys.get(index));
            else chosen.remove(keys.get(index));
        }).setPositiveButton("Save", (dialog, which) -> {
            prefs.edit().putString("order", String.join("\n", chosen)).apply();
            changed.run();
        }).show();
    }

    void launch(App app) {
        try {
            if (installed().containsKey(app.component().flattenToString())) {
                activity.startActivity(Intent.makeMainActivity(app.component())
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED));
                return;
            }
        } catch (ActivityNotFoundException | SecurityException ignored) {
            // The package could have changed or become unavailable since opening the picker.
        }
        Toast.makeText(activity, "App unavailable. Edit your shortcuts.", Toast.LENGTH_LONG).show();
    }
}
