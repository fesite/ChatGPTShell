package com.fesit.chatgptshell;

import android.content.Context;
import android.content.SharedPreferences;

import java.net.IDN;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.Locale;

final class ProxySettings {
    static final String SCHEME_HTTP = "http";
    static final String SCHEME_HTTPS = "https";
    static final String SCHEME_SOCKS = "socks";
    static final String DEFAULT_HOST = "127.0.0.1";
    static final int DEFAULT_PORT = 7890;

    private static final String PREFS_NAME = "shell_settings";
    private static final String KEY_ENABLED = "proxy_enabled";
    private static final String KEY_SCHEME = "proxy_scheme";
    private static final String KEY_HOST = "proxy_host";
    private static final String KEY_PORT = "proxy_port";
    private static final String KEY_USERNAME = "proxy_username";
    private static final String KEY_PASSWORD = "proxy_password";

    final boolean enabled;
    final String scheme;
    final String host;
    final int port;
    final String username;
    final String password;

    ProxySettings(boolean enabled, String scheme, String host, int port,
                  String username, String password) {
        this.enabled = enabled;
        this.scheme = normalizeScheme(scheme);
        this.host = host;
        this.port = port;
        this.username = username != null ? username : "";
        this.password = this.username.isEmpty()
                ? ""
                : (password != null ? password : "");
    }

    static ProxySettings load(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        boolean enabled = prefs.getBoolean(KEY_ENABLED, false);
        String scheme = normalizeScheme(prefs.getString(KEY_SCHEME, SCHEME_HTTP));
        String host = normalizeHost(prefs.getString(KEY_HOST, DEFAULT_HOST));
        if (host == null) {
            host = DEFAULT_HOST;
        }
        int port = prefs.getInt(KEY_PORT, DEFAULT_PORT);
        if (port < 1 || port > 65535) {
            port = DEFAULT_PORT;
        }
        String username = prefs.getString(KEY_USERNAME, "");
        String password = prefs.getString(KEY_PASSWORD, "");
        return new ProxySettings(enabled, scheme, host, port, username, password);
    }

    void save(Context context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_ENABLED, enabled)
                .putString(KEY_SCHEME, scheme)
                .putString(KEY_HOST, host)
                .putInt(KEY_PORT, port)
                .putString(KEY_USERNAME, username)
                .putString(KEY_PASSWORD, password)
                .apply();
    }

    String signature() {
        if (!enabled) {
            return "direct";
        }
        String rule = toProxyRule();
        return hasAuth() ? rule + "|" + username + "|" + password : rule;
    }

    boolean hasAuth() {
        return !username.isEmpty();
    }

    boolean needsSocksBridge() {
        return enabled && SCHEME_SOCKS.equals(scheme) && hasAuth();
    }

    boolean matchesAuthHost(String challengeHost) {
        if (challengeHost == null) {
            return false;
        }
        return stripBrackets(host).equalsIgnoreCase(stripBrackets(challengeHost.trim()));
    }

    private static String stripBrackets(String value) {
        if (value.length() > 2 && value.startsWith("[") && value.endsWith("]")) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    String toProxyRule() {
        return scheme + "://" + host + ":" + port;
    }

    static String normalizeScheme(String raw) {
        if (raw == null) {
            return SCHEME_HTTP;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (SCHEME_HTTPS.equals(value) || SCHEME_SOCKS.equals(value) || SCHEME_HTTP.equals(value)) {
            return value;
        }
        return SCHEME_HTTP;
    }

    static String normalizeHost(String raw) {
        if (raw == null) {
            return null;
        }
        String host = raw.trim();
        if (host.isEmpty()) {
            return null;
        }
        if (host.startsWith("[") || host.endsWith("]")) {
            if (host.length() > 2 && host.startsWith("[") && host.endsWith("]")) {
                String inner = host.substring(1, host.length() - 1);
                return isValidIpv6(inner) ? "[" + inner.toLowerCase(Locale.ROOT) + "]" : null;
            }
            return null;
        }
        if (host.indexOf(':') >= 0) {
            return isValidIpv6(host) ? "[" + host.toLowerCase(Locale.ROOT) + "]" : null;
        }

        String ascii;
        try {
            ascii = IDN.toASCII(host, IDN.ALLOW_UNASSIGNED);
        } catch (IllegalArgumentException e) {
            return null;
        }
        ascii = ascii.toLowerCase(Locale.ROOT);
        if (ascii.isEmpty() || ascii.length() > 253) {
            return null;
        }
        if (ascii.matches("\\d+(\\.\\d+){3}")) {
            for (String part : ascii.split("\\.")) {
                try {
                    int value = Integer.parseInt(part);
                    if (value < 0 || value > 255) {
                        return null;
                    }
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            return ascii;
        }
        for (String label : ascii.split("\\.", -1)) {
            if (label.isEmpty() || label.length() > 63) {
                return null;
            }
            if (label.charAt(0) == '-' || label.charAt(label.length() - 1) == '-') {
                return null;
            }
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                boolean allowed = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-';
                if (!allowed) {
                    return null;
                }
            }
        }
        return ascii;
    }

    private static boolean isValidIpv6(String value) {
        if (value.length() < 2 || value.indexOf(':') < 0) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean allowed = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F')
                    || c == ':'
                    || c == '.';
            if (!allowed) {
                return false;
            }
        }
        try {
            return InetAddress.getByName(value) instanceof Inet6Address;
        } catch (Exception e) {
            return false;
        }
    }
}
