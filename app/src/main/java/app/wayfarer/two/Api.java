package app.wayfarer.two;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.util.Locale;
import org.json.JSONObject;

/** The few HTTPS requests the app makes to its own private server. */
final class Api {
    static final class Failure extends IOException {
        private static final long serialVersionUID = 1L;
        final int status;
        final boolean gone, exists;
        Failure(int status, JSONObject body) {
            super(body.optString("error", "The server refused the request (" + status + ")."));
            this.status = status;
            this.gone = body.optBoolean("gone");
            this.exists = body.optBoolean("exists");
        }
    }

    /** Accepts only a plain HTTPS origin. Test builds also accept the emulator's local HTTP address. */
    static String server(Context c, String value) throws Exception {
        String text = value.trim();
        if (!text.contains("://")) text = "https://" + text;
        URI uri = new URI(text);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.US);
        boolean debug = (c.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        boolean local = debug && "http".equals(scheme) && ("10.0.2.2".equals(uri.getHost()) || "127.0.0.1".equals(uri.getHost()));
        boolean plain = uri.getPath() == null || uri.getPath().isEmpty() || uri.getPath().equals("/");
        if ((!"https".equals(scheme) && !local) || uri.getHost() == null || uri.getRawAuthority() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null || !plain) {
            throw new Exception("Enter the server address only, like https://wayfarer.example.workers.dev");
        }
        String normalized = scheme + "://" + uri.getRawAuthority();
        return new URL(normalized).toURI().toString();
    }

    static JSONObject request(String server, String path, String method, String token, JSONObject body) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(server + path).openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(8000);
        connection.setRequestMethod(method);
        connection.setRequestProperty("Authorization", "Bearer " + token);
        try {
            if (body != null) {
                connection.setRequestProperty("Content-Type", "application/json");
                connection.setDoOutput(true);
                try (OutputStream out = connection.getOutputStream()) { out.write(body.toString().getBytes("UTF-8")); }
            }
            int status = connection.getResponseCode();
            if (status >= 300 && status < 400) throw new IOException("The server redirected the request (" + status + "). Use its final HTTPS address.");
            InputStream in = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (in != null) try (InputStream stream = in) {
                byte[] buffer = new byte[2048];
                int n;
                while ((n = stream.read(buffer)) != -1) {
                    if (out.size() + n > 16384) throw new IOException("The server sent an oversized response.");
                    out.write(buffer, 0, n);
                }
            }
            JSONObject result;
            try { result = new JSONObject(out.size() == 0 ? "{}" : out.toString("UTF-8")); }
            catch (Exception notJson) { throw new IOException("That address did not answer like a Wayfarer server (" + status + ")."); }
            if (status < 200 || status >= 300) throw new Failure(status, result);
            return result;
        } finally { connection.disconnect(); }
    }

    static JSONObject device(JSONObject pairing, String suffix, String method, JSONObject body) throws Exception {
        return request(pairing.getString("server"), "/pair/" + pairing.getString("id") + suffix, method, pairing.getString("device"), body);
    }
}
