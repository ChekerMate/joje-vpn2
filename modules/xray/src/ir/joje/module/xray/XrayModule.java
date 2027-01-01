package ir.joje.module.xray;

import libXray.DialerController;
import libXray.LibXray;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Joje VPN2 downloadable Xray module entry point.
 *
 * Wraps the official XTLS/libXray Android AAR (gomobile). Upstream API
 * (verified against libXray v26.12.31, invoke_model.go / invoke.go and the
 * generated libXray.LibXray Java class in the release AAR):
 *
 *   LibXray.invoke(requestJSON) -> responseJSON
 *   request:  {"apiVersion":3,"method":"runXray","payload":{"xrayJson":"..."}}
 *   response: {"success":true,"data":{...},"error":""}
 *
 * Methods used here: runXray (the old runXrayFromJson no longer exists),
 * stopXray, xrayVersion, convertShareLinksToXrayJson (payload {"text":...},
 * success data {"outbounds":[...]}).
 *
 * IMPORTANT: libXray embeds its own Go runtime. Load this module only in a
 * dedicated process (never the libbox/sing-box process), via DexClassLoader
 * whose librarySearchPath points at the extracted lib/arm64-v8a directory so
 * go.Seq can System.loadLibrary("gojni").
 *
 * The app builds the full Xray JSON itself, including the SOCKS inbound
 * (127.0.0.1:10808) and any PattNG anti-DPI parameters (fm fragment /
 * FinalMask, cs cipherSuites, fp fingerprint) inside the outbound
 * streamSettings; this wrapper passes the JSON through untouched.
 */
public final class XrayModule {

    /** Default SOCKS inbound port the app puts in the Xray JSON. */
    public static final int DEFAULT_SOCKS_PORT = 10808;

    private static final int API_VERSION = 3; // LibXray.LibXrayAPIVersion

    private volatile String lastError = "";
    private volatile int socksPort = -1;

    public XrayModule() {
    }

    /**
     * Start Xray from a complete Xray JSON config.
     *
     * @param configJson full Xray JSON; must contain a socks inbound
     *                   (app uses 127.0.0.1:10808)
     * @return the SOCKS inbound port parsed from the config (10808 if the
     *         config has no explicit socks port), or -1 on failure
     *         (see {@link #lastError()}).
     */
    public synchronized int start(String configJson) {
        if (configJson == null || configJson.trim().isEmpty()) {
            lastError = "empty config";
            return -1;
        }
        String req = "{\"apiVersion\":" + API_VERSION
                + ",\"method\":\"runXray\",\"payload\":{\"xrayJson\":"
                + quote(configJson) + "}}";
        String resp = invoke(req);
        if (!isSuccess(resp)) {
            socksPort = -1;
            return -1;
        }
        lastError = "";
        socksPort = parseSocksPort(configJson);
        return socksPort;
    }

    /** Stop the running Xray instance. Safe to call when not running. */
    public synchronized void stop() {
        String req = "{\"apiVersion\":" + API_VERSION
                + ",\"method\":\"stopXray\",\"payload\":{}}";
        String resp = invoke(req);
        if (isSuccess(resp)) {
            lastError = "";
        }
        socksPort = -1;
    }

    /** Xray-core version reported by libXray (xrayVersion), "" on failure. */
    public String version() {
        String req = "{\"apiVersion\":" + API_VERSION
                + ",\"method\":\"xrayVersion\",\"payload\":{}}";
        String resp = invoke(req);
        if (!isSuccess(resp)) {
            return "";
        }
        String v = extractString(resp, "version");
        return v == null ? "" : v;
    }

    /**
     * Convert share links (vless/vmess/trojan/ss/socks/hysteria2/wireguard,
     * subscriptions, ...) to Xray JSON via libXray
     * convertShareLinksToXrayJson. Returns the raw libXray response JSON:
     * {"success":true,"data":{"outbounds":[...]},"error":""}.
     * Note: only outbounds are returned; the app must add its own inbounds
     * (socks 127.0.0.1:10808), routing and PattNG fm/cs/fp parameters.
     */
    public String convertShareLinks(String text) {
        String req = "{\"apiVersion\":" + API_VERSION
                + ",\"method\":\"convertShareLinksToXrayJson\",\"payload\":{\"text\":"
                + quote(text == null ? "" : text) + "}}";
        return invoke(req);
    }

    /**
     * Register the Android socket protector (VpnService.protect) so Xray's
     * outbound sockets bypass the TUN. Pass an object implementing
     * libXray.DialerController from this module's class loader
     * (protectFd(long) -> boolean). Call before start().
     */
    public void setDialerController(Object controller) {
        if (controller instanceof DialerController) {
            LibXray.registerDialerController((DialerController) controller);
            LibXray.registerListenerController((DialerController) controller);
        } else {
            lastError = "controller does not implement libXray.DialerController";
        }
    }

    /** Last libXray error message ("" if the last call succeeded). */
    public String lastError() {
        return lastError;
    }

    /** SOCKS port of the running instance, -1 when stopped. */
    public int socksPort() {
        return socksPort;
    }

    // ---- internals: minimal JSON handling, no Android/org.json dependency ----

    private String invoke(String requestJson) {
        try {
            String resp = LibXray.invoke(requestJson);
            if (resp == null) {
                lastError = "libXray returned null";
                return "";
            }
            if (!isSuccess(resp)) {
                String err = extractString(resp, "error");
                lastError = err == null || err.isEmpty() ? resp : err;
            }
            return resp;
        } catch (Throwable t) {
            lastError = String.valueOf(t);
            return "";
        }
    }

    private static boolean isSuccess(String resp) {
        return resp != null && Pattern.compile("\"success\"\\s*:\\s*true")
                .matcher(resp).find();
    }

    /** Extract a top-level-ish string field value, unescaping JSON escapes. */
    private static String extractString(String json, String field) {
        if (json == null) return null;
        Matcher m = Pattern.compile(
                "\"" + Pattern.quote(field) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
                .matcher(json);
        if (!m.find()) return null;
        return unescape(m.group(1));
    }

    /**
     * Port of the socks inbound: the "port" value closest to
     * "protocol":"socks" in the config text. Falls back to 10808.
     */
    static int parseSocksPort(String configJson) {
        Matcher proto = Pattern.compile(
                "\"protocol\"\\s*:\\s*\"socks\"", Pattern.CASE_INSENSITIVE)
                .matcher(configJson);
        if (!proto.find()) return DEFAULT_SOCKS_PORT;
        int anchor = proto.start();
        Matcher ports = Pattern.compile("\"port\"\\s*:\\s*(\\d{1,5})")
                .matcher(configJson);
        int best = -1;
        int bestDist = Integer.MAX_VALUE;
        while (ports.find()) {
            int dist = Math.abs(ports.start() - anchor);
            if (dist < bestDist) {
                bestDist = dist;
                best = Integer.parseInt(ports.group(1));
            }
        }
        return best > 0 && best <= 65535 ? best : DEFAULT_SOCKS_PORT;
    }

    private static String quote(String s) {
        StringBuilder b = new StringBuilder(s.length() + 2);
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                case '\b': b.append("\\b"); break;
                case '\f': b.append("\\f"); break;
                default:
                    if (c < 0x20) {
                        b.append(String.format("\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
            }
        }
        return b.append('"').toString();
    }

    private static String unescape(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                b.append(c);
                continue;
            }
            char e = s.charAt(++i);
            switch (e) {
                case 'n': b.append('\n'); break;
                case 'r': b.append('\r'); break;
                case 't': b.append('\t'); break;
                case 'b': b.append('\b'); break;
                case 'f': b.append('\f'); break;
                case 'u':
                    if (i + 4 < s.length()) {
                        try {
                            b.append((char) Integer.parseInt(
                                    s.substring(i + 1, i + 5), 16));
                            i += 4;
                        } catch (NumberFormatException ex) {
                            b.append('u');
                        }
                    } else {
                        b.append('u');
                    }
                    break;
                default: b.append(e); break; // \" \\ \/ and anything else
            }
        }
        return b.toString();
    }
}
