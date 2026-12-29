package com.jini.voice;

import java.net.URI;
import java.net.URL;

/** Resolve only the server set in the app. Never downgrade an explicit HTTPS URL. */
public final class MediaEndpoint {
    private MediaEndpoint() {}

    private static boolean privateV4(String host) {
        if (host == null) return false;
        String[] parts = host.split("[.]", -1);
        if (parts.length != 4) return false;
        int[] octets = new int[4];
        for (int i=0; i<4; i++) {
            if (!parts[i].matches("0|[1-9][0-9]{0,2}")) return false;
            octets[i] = Integer.parseInt(parts[i]);
            if (octets[i] > 255) return false;
        }
        return octets[0] == 10
                || (octets[0] == 172 && octets[1] >= 16 && octets[1] <= 31)
                || (octets[0] == 192 && octets[1] == 168);
    }

    public static URL resolve(String base, String mode) throws Exception {
        if (!"vision".equals(mode) && !"doc".equals(mode)) throw new IllegalArgumentException();
        String raw = base.trim();
        boolean omitted = !raw.contains("://");
        URI uri = new URI(omitted ? "https://" + raw : raw);
        String host = uri.getHost();
        int port = uri.getPort();
        if (host == null || host.isEmpty() || uri.getRawUserInfo() != null ||
                uri.getRawQuery() != null || uri.getRawFragment() != null ||
                port == 0 || port > 65535 || uri.getRawAuthority().endsWith(":"))
            throw new IllegalArgumentException();
        boolean local = privateV4(host) && port == 8095;
        boolean http = "http".equalsIgnoreCase(uri.getScheme()) || (omitted && local);
        if (http) {
            if (!local || !uri.getRawAuthority().equals(host + ":8095"))
                throw new IllegalArgumentException();
        } else if (!"https".equalsIgnoreCase(uri.getScheme())) throw new IllegalArgumentException();
        String path = uri.getRawPath().replaceFirst("/+$", "")
                .replaceFirst("/voice(?:/vision|/doc)?$", "");
        if (http && !path.isEmpty()) throw new IllegalArgumentException();
        return new URI((http ? "http://" : "https://") + uri.getRawAuthority()
                + path + "/voice/" + mode).toURL();
    }
}
