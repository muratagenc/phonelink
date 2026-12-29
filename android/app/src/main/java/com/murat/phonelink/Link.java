package com.murat.phonelink;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Talks to the phonelink server on the user's PC. Settings (addresses, token, certificate pin) come from
 * `python3 -m phonelink setup --phone` over USB. HTTPS that trusts ONLY the PC's own certificate (SHA-256 pin),
 * so nobody in between can read or fake messages; TLS 1.3 only.
 */
public class Link {
    public static class Fail extends Exception { Fail(String m) { super(m); } }

    final SharedPreferences prefs;
    private SSLSocketFactory factory;
    private String factoryPin;

    Link(Context c) { prefs = c.getSharedPreferences("link", Context.MODE_PRIVATE); }

    // ------------------------------------------------------------------ settings
    boolean configured() { return !token().isEmpty() && !pin().isEmpty() && !urls().isEmpty(); }
    String token() { return prefs.getString("token", ""); }
    String pin() { return prefs.getString("pin", ""); }
    long lastId() { return prefs.getLong("last_id", 0); }
    void setLastId(long id) { prefs.edit().putLong("last_id", id).apply(); }

    List<String> urls() {
        List<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(prefs.getString("urls", "[]"));
            for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
            JSONArray extra = new JSONArray(prefs.getString("extra_urls", "[]"));   // typed in by the user
            for (int i = 0; i < extra.length(); i++) if (!out.contains(extra.getString(i))) out.add(0, extra.getString(i));
        } catch (Exception ignored) { }
        return out;
    }

    /** From `phonelink setup --phone`: base64 JSON {urls, token, pin}. */
    void applySetup(String blob) throws Exception {
        JSONObject o = new JSONObject(new String(Base64.decode(blob, Base64.URL_SAFE), StandardCharsets.UTF_8));
        prefs.edit().putString("urls", o.getJSONArray("urls").toString()).putString("token", o.getString("token"))
                .putString("pin", o.getString("pin")).apply();
    }

    /** The server tells us its current addresses on every poll (Wi-Fi/Tailscale addresses can change). */
    void updateUrls(JSONArray a) {
        // Merge, never replace: one poll without the Tailscale address must not cut the phone off for good
        // (2026-12-29). New addresses go first; older ones stay after them (at most 8 kept).
        if (a == null || a.length() == 0) return;
        try {
            JSONArray old = new JSONArray(prefs.getString("urls", "[]")), out = new JSONArray();
            java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
            for (int i = 0; i < a.length(); i++) seen.add(a.getString(i));
            for (int i = 0; i < old.length(); i++) seen.add(old.getString(i));
            for (String u : seen) { if (out.length() >= 8) break; out.put(u); }
            prefs.edit().putString("urls", out.toString()).apply();
        } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------------ HTTPS with pinning
    private SSLSocketFactory factory() throws Exception {
        final String pin = pin();
        if (factory != null && pin.equals(factoryPin)) return factory;
        TrustManager tm = new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] chain, String t) throws CertificateException {
                throw new CertificateException("no client certs");
            }
            public void checkServerTrusted(X509Certificate[] chain, String t) throws CertificateException {
                if (chain == null || chain.length == 0) throw new CertificateException("no certificate");
                try {
                    byte[] h = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                    String got = Base64.encodeToString(h, Base64.NO_WRAP);
                    if (!MessageDigest.isEqual(got.getBytes(), pin.getBytes()))
                        throw new CertificateException("not the PC's certificate");
                } catch (CertificateException e) { throw e; }
                catch (Exception e) { throw new CertificateException(e); }
            }
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        SSLContext ctx = SSLContext.getInstance("TLSv1.3");
        ctx.init(null, new TrustManager[]{tm}, null);
        factory = ctx.getSocketFactory();
        factoryPin = pin;
        return factory;
    }

    JSONObject call(String base, String method, String path, JSONObject body, int timeoutMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(base + path).openConnection();
        if (c instanceof HttpsURLConnection) {
            HttpsURLConnection h = (HttpsURLConnection) c;
            h.setSSLSocketFactory(factory());
            h.setHostnameVerifier((host, s) -> true);   // identity = the pinned certificate, checked above
        } else throw new Fail("only https is allowed");
        c.setConnectTimeout(10000);
        c.setReadTimeout(timeoutMs);
        c.setRequestMethod(method);
        c.setRequestProperty("Authorization", "Bearer " + token());
        c.setRequestProperty("Accept", "application/json");
        try {
            if (body != null) {
                byte[] b = body.toString().getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setFixedLengthStreamingMode(b.length);
                try (OutputStream os = c.getOutputStream()) { os.write(b); }
            }
            int code = c.getResponseCode();
            InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (in != null) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                in.close();
            }
            if (code == 401) throw new Fail("the PC refused the key (run phonelink setup --phone again)");
            if (code >= 400) throw new Fail("server said " + code);
            return new JSONObject(out.toString("UTF-8"));
        } finally { c.disconnect(); }
    }
}
