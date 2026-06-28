package org.onetwoone.gateway.config;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Export / import all gateway settings as a single JSON document, for backup and
 * for migrating a configuration to another device via the web admin.
 *
 * <p>Captures the three SharedPreferences stores generically via {@link
 * SharedPreferences#getAll()} so newly added keys are included automatically. Each
 * value is wrapped as <code>{ "t": &lt;type&gt;, "v": &lt;value&gt; }</code> because
 * SharedPreferences is type-strict: a value put back with the wrong type would throw
 * {@link ClassCastException} on the next typed read. The wrapper lets restore re-put
 * each value with its exact original type.
 *
 * <p>Restore is <b>Replace</b> per applied group (the store is cleared, then
 * repopulated). The {@code general} group is always applied; {@code audio}/{@code mute}
 * are device-specific and only applied when the caller opts in.
 */
public class SettingsBackup {

    private static final String TAG = "SettingsBackup";

    public static final String FORMAT = "gsm-sip-gateway-backup";
    public static final int VERSION = 1;

    // Group name -> SharedPreferences file name (same literals used across the app).
    private static final Map<String, String> GROUP_FILES = new LinkedHashMap<>();
    // Group name -> whether it holds device-specific settings (skippable on restore).
    private static final Map<String, Boolean> GROUP_DEVICE_SPECIFIC = new LinkedHashMap<>();

    static {
        GROUP_FILES.put("general", "gateway_prefs");
        GROUP_FILES.put("audio", "gsm_audio_config");
        GROUP_FILES.put("mute", "device_mute_prefs");

        GROUP_DEVICE_SPECIFIC.put("general", false);
        GROUP_DEVICE_SPECIFIC.put("audio", true);
        GROUP_DEVICE_SPECIFIC.put("mute", true);
    }

    private final Context context;

    public SettingsBackup(Context context) {
        this.context = context.getApplicationContext();
    }

    // ========== Export ==========

    /**
     * Build the backup document from the current settings.
     */
    public JSONObject export() throws Exception {
        JSONObject root = new JSONObject();
        root.put("format", FORMAT);
        root.put("version", VERSION);
        root.put("appVersionCode", getAppVersionCode());
        root.put("createdAt", System.currentTimeMillis());

        JSONObject groups = new JSONObject();
        for (Map.Entry<String, String> e : GROUP_FILES.entrySet()) {
            String group = e.getKey();
            SharedPreferences prefs = context.getSharedPreferences(e.getValue(), Context.MODE_PRIVATE);

            JSONObject groupObj = new JSONObject();
            groupObj.put("_deviceSpecific", Boolean.TRUE.equals(GROUP_DEVICE_SPECIFIC.get(group)));

            for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
                JSONObject wrapped = encodeValue(entry.getValue());
                if (wrapped != null) {
                    groupObj.put(entry.getKey(), wrapped);
                }
            }
            groups.put(group, groupObj);
        }
        root.put("groups", groups);
        return root;
    }

    /**
     * Wrap a SharedPreferences value as {@code {"t": type, "v": value}}, or null if
     * the type is unsupported.
     */
    private JSONObject encodeValue(Object value) throws Exception {
        if (value == null) {
            return null;
        }
        JSONObject obj = new JSONObject();
        if (value instanceof Boolean) {
            obj.put("t", "boolean");
            obj.put("v", (Boolean) value);
        } else if (value instanceof Integer) {
            obj.put("t", "int");
            obj.put("v", (Integer) value);
        } else if (value instanceof Long) {
            obj.put("t", "long");
            obj.put("v", (Long) value);
        } else if (value instanceof Float) {
            obj.put("t", "float");
            obj.put("v", (double) (Float) value);
        } else if (value instanceof String) {
            obj.put("t", "string");
            obj.put("v", (String) value);
        } else if (value instanceof Set) {
            obj.put("t", "stringset");
            JSONArray arr = new JSONArray();
            for (Object s : (Set<?>) value) {
                arr.put(String.valueOf(s));
            }
            obj.put("v", arr);
        } else {
            Log.w(TAG, "Skipping unsupported pref type: " + value.getClass());
            return null;
        }
        return obj;
    }

    // ========== Restore ==========

    /**
     * Apply a backup document. {@code general} is always applied; {@code audio}/{@code
     * mute} are applied only when {@code applyDeviceSpecific} is true. Each applied
     * group is cleared first (Replace).
     *
     * @throws IllegalArgumentException if the document is not a recognized/supported backup
     */
    public void restore(JSONObject backup, boolean applyDeviceSpecific) throws Exception {
        if (backup == null) {
            throw new IllegalArgumentException("Empty backup");
        }
        if (!FORMAT.equals(backup.optString("format"))) {
            throw new IllegalArgumentException("Not a gateway backup file");
        }
        int version = backup.optInt("version", -1);
        if (version < 1 || version > VERSION) {
            throw new IllegalArgumentException("Unsupported backup version: " + version);
        }

        JSONObject groups = backup.optJSONObject("groups");
        if (groups == null) {
            throw new IllegalArgumentException("Backup has no groups");
        }

        for (Map.Entry<String, String> e : GROUP_FILES.entrySet()) {
            String group = e.getKey();
            if (Boolean.TRUE.equals(GROUP_DEVICE_SPECIFIC.get(group)) && !applyDeviceSpecific) {
                continue; // skip device-specific group
            }
            JSONObject groupObj = groups.optJSONObject(group);
            if (groupObj == null) {
                continue; // group absent in this backup
            }

            SharedPreferences prefs = context.getSharedPreferences(e.getValue(), Context.MODE_PRIVATE);
            SharedPreferences.Editor editor = prefs.edit();
            editor.clear(); // Replace

            JSONArray keys = groupObj.names();
            if (keys != null) {
                for (int i = 0; i < keys.length(); i++) {
                    String key = keys.getString(i);
                    if (key.startsWith("_")) {
                        continue; // metadata like _deviceSpecific
                    }
                    JSONObject wrapped = groupObj.optJSONObject(key);
                    if (wrapped == null) {
                        continue;
                    }
                    decodeAndPut(editor, group, key, wrapped);
                }
            }

            // Safety: never let a restore disable the web server the user is using.
            if ("general".equals(group)) {
                editor.putBoolean("web_interface_enabled", true);
            }

            editor.apply();
        }
    }

    /**
     * Re-put one typed value, validating critical keys.
     */
    private void decodeAndPut(SharedPreferences.Editor editor, String group, String key,
                              JSONObject wrapped) throws Exception {
        String type = wrapped.optString("t");
        switch (type) {
            case "boolean":
                editor.putBoolean(key, wrapped.optBoolean("v"));
                break;
            case "int": {
                int v = wrapped.optInt("v");
                if ("sip_port".equals(key) && (v < 1 || v > 65535)) {
                    Log.w(TAG, "Ignoring out-of-range sip_port=" + v);
                    break;
                }
                editor.putInt(key, v);
                break;
            }
            case "long":
                editor.putLong(key, wrapped.optLong("v"));
                break;
            case "float":
                editor.putFloat(key, (float) wrapped.optDouble("v"));
                break;
            case "string":
                editor.putString(key, wrapped.optString("v"));
                break;
            case "stringset": {
                Set<String> set = new HashSet<>();
                JSONArray arr = wrapped.optJSONArray("v");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        set.add(arr.getString(i));
                    }
                }
                editor.putStringSet(key, set);
                break;
            }
            default:
                Log.w(TAG, "Skipping key with unknown type: " + key + " (" + type + ")");
        }
    }

    // ========== Helpers ==========

    private int getAppVersionCode() {
        try {
            PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return pi.versionCode;
        } catch (Exception e) {
            return -1;
        }
    }
}
