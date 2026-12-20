package com.example.booth;

import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * PC 출력 호스트(apps/print-host) 클라이언트. 기기의 127.0.0.1:4317은 `adb reverse`로 PC 호스트에 이어진다.
 * 호스트의 루프백·Origin·세션 검사를 그대로 통과하도록 웹과 같은 헤더·페어링 흐름을 쓴다.
 * 모든 메서드는 네트워크를 쓰므로 메인 스레드에서 부르지 않는다.
 */
final class Host {

    static final String BASE = "http://127.0.0.1:4317";

    /** 호스트가 돌려준 오류. code는 API_CONTRACT의 오류 코드, NETWORK는 연결 실패. */
    static final class HostError extends Exception {
        final String code;
        final int status;

        HostError(String code, int status, String message) {
            super(message);
            this.code = code;
            this.status = status;
        }
    }

    private String cookie; // ysfourcut_session=…, 메모리에만

    JSONObject profile() throws HostError {
        return call("GET", "/api/printer-profile", null);
    }

    JSONObject submit(String clientJobId, JSONObject profile, Strip.Result r) throws HostError {
        try {
            JSONObject bitmap = new JSONObject()
                    .put("widthDots", r.width).put("heightDots", r.height)
                    .put("strideBytes", (r.width + 7) / 8)
                    .put("bitOrder", "msb-first").put("blackBit", 1)
                    .put("dataBase64", Base64.encodeToString(r.packed(), Base64.NO_WRAP));
            JSONObject body = new JSONObject().put("schemaVersion", 1).put("clientJobId", clientJobId)
                    .put("profileId", profile.getString("profileId"))
                    .put("profileRevision", profile.getString("revision"))
                    .put("bitmap", bitmap);
            // 같은 clientJobId는 서버가 같은 작업으로 돌려주므로 세션 재연결 후 한 번 더 보내도 두 장이 되지 않는다.
            return call("POST", "/api/print-jobs", body);
        } catch (org.json.JSONException e) {
            throw new HostError("CLIENT", 0, e.getMessage());
        }
    }

    JSONObject job(String clientJobId) throws HostError {
        return call("GET", "/api/print-jobs/" + clientJobId, null);
    }

    private JSONObject call(String method, String path, JSONObject body) throws HostError {
        if (cookie == null) pair();
        try {
            return send(method, path, body);
        } catch (HostError e) {
            if (!"SESSION_REQUIRED".equals(e.code) && !"SESSION_INVALID".equals(e.code)) throw e;
            pair(); // 호스트 재시작 등으로 세션이 사라졌다
            return send(method, path, body);
        }
    }

    /** GET /pair의 302 Location fragment에서 일회용 코드를 받아 세션으로 바꾼다. */
    private void pair() throws HostError {
        cookie = null;
        HttpURLConnection c = open("GET", "/pair");
        c.setInstanceFollowRedirects(false);
        String location;
        try {
            location = c.getResponseCode() == 302 ? c.getHeaderField("Location") : null;
        } catch (IOException e) {
            throw network(e);
        } finally {
            c.disconnect();
        }
        int at = location == null ? -1 : location.indexOf("bootstrap=");
        if (at < 0) throw new HostError("PAIR_FAILED", 0, "호스트 연결을 시작하지 못했어요");
        String code = location.substring(at + "bootstrap=".length());
        try {
            sendRaw("POST", "/api/bootstrap", new JSONObject().put("schemaVersion", 1).put("code", code), true);
        } catch (org.json.JSONException e) {
            throw new HostError("CLIENT", 0, e.getMessage());
        }
        if (cookie == null) throw new HostError("PAIR_FAILED", 0, "호스트 세션을 받지 못했어요");
    }

    private JSONObject send(String method, String path, JSONObject body) throws HostError {
        return sendRaw(method, path, body, false);
    }

    private JSONObject sendRaw(String method, String path, JSONObject body, boolean takeCookie) throws HostError {
        HttpURLConnection c = open(method, path);
        try {
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream o = c.getOutputStream()) {
                    o.write(bytes);
                }
            }
            int status = c.getResponseCode();
            if (takeCookie) {
                String set = c.getHeaderField("Set-Cookie");
                if (set != null && set.startsWith("ysfourcut_session=")) cookie = set.split(";", 2)[0];
            }
            InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
            JSONObject json = new JSONObject(in == null ? "{}" : read(in));
            if (status >= 400) {
                JSONObject err = json.optJSONObject("error");
                throw new HostError(err == null ? "HTTP_" + status : err.optString("code"), status,
                        err == null ? "" : err.optString("message"));
            }
            return json;
        } catch (IOException e) {
            throw network(e);
        } catch (org.json.JSONException e) {
            throw new HostError("BAD_RESPONSE", 0, e.getMessage());
        } finally {
            c.disconnect();
        }
    }

    private HttpURLConnection open(String method, String path) throws HostError {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(BASE + path).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(3000);
            c.setReadTimeout(15000);
            c.setUseCaches(false);
            c.setRequestProperty("X-YSFourcut-Client", "web");
            if (!"GET".equals(method)) c.setRequestProperty("Origin", BASE);
            if (cookie != null) c.setRequestProperty("Cookie", cookie);
            return c;
        } catch (IOException e) {
            throw network(e);
        }
    }

    private static HostError network(IOException e) {
        return new HostError("NETWORK", 0, "PC 출력 프로그램에 연결하지 못했어요");
    }

    private static String read(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        return out.toString("UTF-8");
    }
}
