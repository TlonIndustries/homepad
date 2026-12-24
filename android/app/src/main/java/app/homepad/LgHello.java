package app.homepad;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Request only the webOS capabilities used by the local remote. */
final class LgHello {
    static JSONObject message(String key) throws JSONException {
        JSONArray permissions = new JSONArray();
        for (String permission : new String[]{
                "CONTROL_AUDIO", "CONTROL_POWER", "CONTROL_INPUT_MEDIA_PLAYBACK",
                "CONTROL_INPUT_JOYSTICK", "CONTROL_MOUSE_AND_KEYBOARD", "CONTROL_INPUT_TV",
                "READ_APP_STATUS", "READ_RUNNING_APPS", "READ_INSTALLED_APPS",
                "READ_INPUT_DEVICE_LIST", "READ_POWER_STATE", "READ_NETWORK_STATE"
        }) permissions.put(permission);
        JSONObject manifest = new JSONObject().put("manifestVersion",1).put("appVersion","1.0")
                .put("permissions",permissions);
        JSONObject payload = new JSONObject().put("manifest",manifest).put("forcePairing",false);
        if (key.isEmpty()) payload.put("pairingType","PROMPT");
        else payload.put("client-key",key);
        return new JSONObject().put("id","register_0").put("type","register").put("payload",payload);
    }
}
