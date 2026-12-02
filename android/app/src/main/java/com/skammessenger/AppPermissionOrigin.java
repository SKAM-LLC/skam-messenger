package com.skammessenger;

import java.net.URI;
import java.net.URISyntaxException;

/** Restricts hardware permissions to the HTTPS origin serving the bundled app. */
final class AppPermissionOrigin {
    private AppPermissionOrigin() {}

    static boolean mayCaptureAudio(String origin) {
        if (origin == null) return false;
        try {
            URI uri = new URI(origin);
            String path = uri.getRawPath();
            // Chromium may serialize the app origin with a trailing slash. Compare
            // its components, not the spelling, while rejecting external frames,
            // alternate ports, credentials and anything that is not an origin.
            return "https".equalsIgnoreCase(uri.getScheme())
                && "localhost".equalsIgnoreCase(uri.getHost())
                && (uri.getPort() == -1 || uri.getPort() == 443)
                && uri.getRawUserInfo() == null
                && uri.getRawQuery() == null
                && uri.getRawFragment() == null
                && ("".equals(path) || "/".equals(path));
        } catch (URISyntaxException ignored) {
            return false;
        }
    }
}
