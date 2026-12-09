package com.github.tvbox.osc.update;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.security.MessageDigest;
import java.util.HashMap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class UpdateDownloaderTest {

    @Test
    public void verifySha256MatchesValidFileAndRejectsMismatch() throws Exception {
        File tmp = File.createTempFile("summertv-update-test", ".apk");
        try {
            byte[] payload = "SummerTV-InAppUpdate-TestPayload-v1.0.26".getBytes("UTF-8");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(payload);
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            String expected = UpdateDownloader.bytesToHex(md.digest(payload));

            assertEquals(64, expected.length());
            assertTrue(UpdateDownloader.verifySha256(tmp, expected));
            assertTrue(UpdateDownloader.verifySha256(tmp, expected.toUpperCase()));
            assertFalse(UpdateDownloader.verifySha256(tmp, "0000000000000000000000000000000000000000000000000000000000000000"));
            assertFalse(UpdateDownloader.verifySha256(tmp, "short"));
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    @Test
    public void selectVariantPicksMatchingFlavor() {
        UpdateInfo info = new UpdateInfo();
        info.versionCode = 27;
        info.apks = new HashMap<>();
        UpdateInfo.Asset a = new UpdateInfo.Asset();
        a.url = "https://github.com/10000ge10000/Summer-Tv/releases/download/v1.0.27/SummerTV-v1.0.27-universal.apk";
        a.sha256 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        info.apks.put("universalGenericNormal", a);

        info.selectVariant("universalGenericNormal");
        assertEquals(a.url, info.apkUrl);
        assertEquals(a.sha256, info.sha256);
        assertTrue(info.isValid());
    }
}
