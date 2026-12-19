package tv.dumbtv.home;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.util.Base64;
import android.view.KeyEvent;
import android.view.ViewConfiguration;
import android.widget.EditText;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** Bridges the launcher button to the paired Sony TV in the local network. */
final class BraviaHome {
    private static final String IRCC_ACTION = "urn:schemas-sony-com:service:IRCC:1";
    private static final String HOME = "AAAAAQAAAAEAAABgAw==";
    private static final String BACK = "AAAAAgAAAJcAAAAjAw==";
    private static final String STRONG_INPUT = "AAAAAgAAABoAAABbAw==";
    private static final int MAX_PENDING_KEYS = 4;
    private static final long SOURCE_SETTLE_MS = 1700;
    private static final long SOURCE_POLL_MS = 750;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService sourceIo = Executors.newSingleThreadExecutor();
    private final Runnable sourceCheck = this::checkSource;

    private final Activity activity;
    private final Executor io;
    private final Consumer<Boolean> modeChanged;
    private boolean busy;
    private boolean controlling;
    private boolean longBack;
    private int pendingKeys;
    private long lastRepeat;
    private int modeGeneration;
    private int strongSourceReports;

    BraviaHome(Activity activity, Executor io, Consumer<Boolean> modeChanged) {
        this.activity = activity;
        this.io = io;
        this.modeChanged = modeChanged;
    }

    void open() {
        SharedPreferences auth = preferences();
        String cookie = auth.getString("cookie", "");
        String key = auth.getString("key", "");
        if (cookie.isEmpty() && key.isEmpty()) {
            showPairing();
            return;
        }
        run(() -> sendHome(cookie, key, false));
    }

    void toggle() {
        if (controlling) run(this::returnToStrong);
        else open();
    }

    boolean dispatch(KeyEvent event) {
        if (!controlling) return false;
        int key = event.getKeyCode();
        if (key == KeyEvent.KEYCODE_BACK) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) longBack = false;
                longBack |= event.isLongPress();
            } else if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                if (longBack || event.getEventTime() - event.getDownTime() >= ViewConfiguration.getLongPressTimeout()) {
                    run(this::returnToStrong);
                } else {
                    forward(BACK);
                }
            }
            return true;
        }

        String command = remoteCode(key);
        if (command == null) return false;
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() == 0) {
                lastRepeat = event.getEventTime();
                forward(command);
            } else if (event.getEventTime() - lastRepeat >= 160 && repeatable(key)) {
                lastRepeat = event.getEventTime();
                forward(command);
            }
        }
        return true;
    }

    private static String remoteCode(int key) {
        switch (key) {
            case KeyEvent.KEYCODE_DPAD_UP: return "AAAAAQAAAAEAAAB0Aw==";
            case KeyEvent.KEYCODE_DPAD_DOWN: return "AAAAAQAAAAEAAAB1Aw==";
            case KeyEvent.KEYCODE_DPAD_LEFT: return "AAAAAQAAAAEAAAA0Aw==";
            case KeyEvent.KEYCODE_DPAD_RIGHT: return "AAAAAQAAAAEAAAAzAw==";
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER: return "AAAAAQAAAAEAAABlAw==";
            case KeyEvent.KEYCODE_MENU: return "AAAAAgAAAMQAAABLAw==";
            case KeyEvent.KEYCODE_VOLUME_UP: return "AAAAAQAAAAEAAAASAw==";
            case KeyEvent.KEYCODE_VOLUME_DOWN: return "AAAAAQAAAAEAAAATAw==";
            case KeyEvent.KEYCODE_VOLUME_MUTE: return "AAAAAQAAAAEAAAAUAw==";
            default: return null;
        }
    }

    private static boolean repeatable(int key) {
        return key >= KeyEvent.KEYCODE_DPAD_UP && key <= KeyEvent.KEYCODE_DPAD_RIGHT
                || key == KeyEvent.KEYCODE_VOLUME_UP || key == KeyEvent.KEYCODE_VOLUME_DOWN;
    }

    private void forward(String command) {
        if (busy || pendingKeys >= MAX_PENDING_KEYS) return;
        pendingKeys++;
        io.execute(() -> {
            try {
                int status = sendPaired(command);
                if (status != 200) hint("Sony hat den Fernbedienungsbefehl abgelehnt.");
            } catch (IOException e) {
                hint("Sony konnte nicht erreicht werden.");
            } finally {
                activity.runOnUiThread(() -> pendingKeys--);
            }
        });
    }

    private void returnToStrong() throws IOException {
        if (sendPaired(STRONG_INPUT) == 200) activity.runOnUiThread(() -> setControlling(false));
        else hint("Sony hat den Wechsel zu HDMI 2 abgelehnt.");
    }

    private int sendPaired(String command) throws IOException {
        SharedPreferences auth = preferences();
        return sendCommand(command, auth.getString("cookie", ""), auth.getString("key", ""));
    }

    private void setControlling(boolean enabled) {
        controlling = enabled;
        longBack = false;
        modeGeneration++;
        strongSourceReports = 0;
        modeChanged.accept(enabled);
        ui.removeCallbacks(sourceCheck);
        if (enabled) ui.postDelayed(sourceCheck, SOURCE_SETTLE_MS);
    }

    void close() {
        controlling = false;
        ui.removeCallbacks(sourceCheck);
        sourceIo.shutdownNow();
    }

    private void checkSource() {
        if (!controlling || activity.isDestroyed()) return;
        int generation = modeGeneration;
        sourceIo.execute(() -> {
            boolean strongSelected = isStrongSelected();
            ui.post(() -> {
                if (!controlling || modeGeneration != generation) return;
                strongSourceReports = strongSelected ? strongSourceReports + 1 : 0;
                if (strongSourceReports >= 2) setControlling(false);
                else ui.postDelayed(sourceCheck, SOURCE_POLL_MS);
            });
        });
    }

    private boolean isStrongSelected() {
        HttpURLConnection connection = null;
        try {
            connection = connect("avContent", "application/json");
            connection.setConnectTimeout(750);
            connection.setReadTimeout(750);
            SharedPreferences auth = preferences();
            String cookie = auth.getString("cookie", "");
            String key = auth.getString("key", "");
            if (!key.isEmpty()) connection.setRequestProperty("X-Auth-PSK", key);
            if (!cookie.isEmpty()) connection.setRequestProperty("Cookie", cookie);
            int status = post(connection, "{\"method\":\"getPlayingContentInfo\",\"version\":\"1.0\",\"id\":1,\"params\":[]}");
            if (status != 200) return false;
            JSONArray result = readJson(connection).optJSONArray("result");
            JSONObject playback = result == null ? null : result.optJSONObject(0);
            return playback != null
                    && playback.optString("uri").matches("extInput:(?:hdmi|cec)\\?(?:[^&]+&)*port=2(?:&.*)?");
        } catch (IOException | JSONException e) {
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private SharedPreferences preferences() {
        return activity.getSharedPreferences("braviaHome", Activity.MODE_PRIVATE);
    }

    private void showPairing() {
        new AlertDialog.Builder(activity).setTitle(tr("Sony koppeln"))
                .setPositiveButton(tr("PIN anfordern"), (dialog, which) -> run(() -> register(null)))
                .setNeutralButton(tr("TV-IP-Schlüssel"), (dialog, which) -> showInput(true))
                .setNegativeButton(tr("Abbrechen"), null)
                .show();
    }

    private void showInput(boolean key) {
        String title = tr(key ? "TV-IP-Schlüssel" : "Sony-PIN");
        EditText input = new EditText(activity);
        input.setSingleLine(true);
        input.setHint(title);
        input.setInputType(key ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                : InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(key ? 80 : 8)});
        AlertDialog prompt = new AlertDialog.Builder(activity).setTitle(title)
                .setView(input).setPositiveButton(tr("Sony koppeln"), null)
                .setNegativeButton(tr("Abbrechen"), null).create();
        prompt.show();
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String value = input.getText().toString().trim();
            if (value.isEmpty()) return;
            prompt.dismiss();
            if (key) run(() -> sendHome("", value, true));
            else run(() -> register(value));
        });
    }

    private void register(String pin) throws IOException, JSONException {
        SharedPreferences auth = preferences();
        String client = auth.getString("client", "");
        if (client.isEmpty()) {
            client = "DumbtvStrong:" + UUID.randomUUID();
            auth.edit().putString("client", client).apply();
        }
        JSONObject remote = new JSONObject().put("clientid", client)
                .put("nickname", "dumbtv Strong").put("level", "private");
        JSONObject request = new JSONObject().put("method", "actRegister").put("version", "1.0")
                .put("id", 1).put("params", new JSONArray().put(remote).put(new JSONArray()));
        HttpURLConnection connection = connect("accessControl", "application/json");
        try {
            if (pin != null) {
                String token = Base64.encodeToString((":" + pin).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
                connection.setRequestProperty("Authorization", "Basic " + token);
            }
            int status = post(connection, request.toString());
            if ((status == 401 || status == 403) && pin == null) {
                activity.runOnUiThread(() -> showInput(false));
                return;
            }
            if (status == 200) {
                JSONObject reply = readJson(connection);
                JSONArray error = reply.optJSONArray("error");
                if (pin == null && error != null && (error.optInt(0) == 401 || error.optInt(0) == 403)) {
                    activity.runOnUiThread(() -> showInput(false));
                    return;
                }
                String cookie = connection.getHeaderField("Set-Cookie");
                if (reply.has("result") && cookie != null && cookie.startsWith("auth=")) {
                    String token = cookie.split(";", 2)[0];
                    sendHome(token, "", true);
                    return;
                }
            }
            hint("Sony hat die Kopplung abgelehnt.");
        } finally {
            connection.disconnect();
        }
    }

    private void sendHome(String cookie, String key, boolean save) throws IOException {
        int status = sendCommand(HOME, cookie, key);
        if (status == 200) {
            if (save) preferences().edit().putString("cookie", cookie).putString("key", key).apply();
            activity.runOnUiThread(() -> setControlling(true));
        } else if (!save && (status == 401 || status == 403)) {
            preferences().edit().remove("cookie").remove("key").apply();
            activity.runOnUiThread(this::showPairing);
        } else {
            hint("Sony hat den Home-Befehl abgelehnt.");
        }
    }

    private static int sendCommand(String command, String cookie, String key) throws IOException {
        HttpURLConnection connection = connect("IRCC", "text/xml; charset=UTF-8");
        try {
            connection.setRequestProperty("SOAPACTION", "\"" + IRCC_ACTION + "#X_SendIRCC\"");
            if (!key.isEmpty()) connection.setRequestProperty("X-Auth-PSK", key);
            if (!cookie.isEmpty()) connection.setRequestProperty("Cookie", cookie);
            String xml = "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\">"
                    + "<s:Body><u:X_SendIRCC xmlns:u=\"" + IRCC_ACTION + "\">"
                    + "<IRCCCode>" + command + "</IRCCCode>"
                    + "</u:X_SendIRCC></s:Body></s:Envelope>";
            return post(connection, xml);
        } finally {
            connection.disconnect();
        }
    }

    private static HttpURLConnection connect(String service, String contentType) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(
                "http", BraviaTarget.HOST, "/sony/" + service).openConnection();
        connection.setConnectTimeout(2500);
        connection.setReadTimeout(4500);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", contentType);
        return connection;
    }

    private static int post(HttpURLConnection connection, String data) throws IOException {
        byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
        connection.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream output = connection.getOutputStream()) {
            output.write(bytes);
        }
        return connection.getResponseCode();
    }

    private static JSONObject readJson(HttpURLConnection connection) throws IOException, JSONException {
        try (InputStream input = connection.getInputStream(); ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[1024];
            for (int count; (count = input.read(chunk)) != -1;) {
                if (buffer.size() + count > 16384) throw new IOException("Sony response too large");
                buffer.write(chunk, 0, count);
            }
            return new JSONObject(buffer.toString("UTF-8"));
        }
    }

    private String tr(String text) {
        return Language.text(activity, text);
    }

    private void hint(String text) {
        activity.runOnUiThread(() -> Toast.makeText(activity, tr(text), Toast.LENGTH_LONG).show());
    }

    private void run(Request request) {
        if (busy) return;
        busy = true;
        io.execute(() -> {
            try {
                request.execute();
            } catch (IOException | JSONException e) {
                hint("Sony konnte nicht erreicht werden.");
            } finally {
                activity.runOnUiThread(() -> busy = false);
            }
        });
    }

    private interface Request {
        void execute() throws IOException, JSONException;
    }
}
