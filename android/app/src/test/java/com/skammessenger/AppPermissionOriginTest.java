package com.skammessenger;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AppPermissionOriginTest {
    @Test
    public void grantsBundledAppOriginWithOrWithoutWebViewTrailingSlash() {
        assertTrue(AppPermissionOrigin.mayCaptureAudio("https://localhost"));
        assertTrue(AppPermissionOrigin.mayCaptureAudio("https://localhost/"));
        assertTrue(AppPermissionOrigin.mayCaptureAudio("https://localhost:443/"));
        assertTrue(AppPermissionOrigin.mayCaptureAudio("HTTPS://LOCALHOST/"));
    }

    @Test
    public void deniesThirdPartyFramesAndDifferentOrigins() {
        String[] untrustedOrigins = {
            "https://www.youtube.com/", "https://localhost.evil.test/",
            "https://evil-localhost/", "https://localhost./",
            "https://localhost@evil.test/", "https://evil.test@localhost/",
            "https://localhost:444/", "http://localhost/", "http://localhost:443/",
            "https://127.0.0.1/", "https://[::1]/", "file://localhost/",
            "https://%6cocalhost/", "https://localhost%2eevil.test/"
        };
        for (String origin : untrustedOrigins) {
            assertFalse("must deny " + origin, AppPermissionOrigin.mayCaptureAudio(origin));
        }
    }

    @Test
    public void deniesMalformedValuesAndUrlsThatAreNotOrigins() {
        String[] invalidOrigins = {
            null, "", "null", "localhost", "https:localhost", "//localhost/",
            " https://localhost/", "https://localhost\\@evil.test/",
            "https://localhost/other", "https://localhost//", "https://localhost/%2f",
            "https://localhost/?other", "https://localhost/#other",
            "https://localhost/?", "https://localhost/#", "https://localhost:wrong/"
        };
        for (String origin : invalidOrigins) {
            assertFalse("must deny " + origin, AppPermissionOrigin.mayCaptureAudio(origin));
        }
    }
}
