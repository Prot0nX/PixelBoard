package com.akshaykadam.pixelboard.extension.tinyasr;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.text.Editable;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.InputConnection;
import android.widget.EditText;
import android.widget.ListView;

import com.akshaykadam.pixelboard.extension.settings.GboardPatchesSettingsActivity;
import com.akshaykadam.pixelboard.extension.settings.GboardPatchesSettingsContract;

import org.junit.After;
import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowDialog;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

@RunWith(RobolectricTestRunner.class)
public final class TinyAsrUnitTest {

    @After
    public void tearDown() {
        TinyAsrNative.setBridgeForTesting(null);
        TinyAsrDownloadManager.resetForTesting();
        TinyAsrModelStorage.resetCachesForTesting();
    }

    @Test
    public void editorSessionNeverDuplicatesPartialsEvenWhenEditorDropsComposing() {
        EditText editText = new EditText(RuntimeEnvironment.getApplication());
        InputConnection hostileIc = new BaseInputConnection(editText, true) {
            @Override
            public Editable getEditable() {
                return editText.getText();
            }

            @Override
            public boolean setComposingText(CharSequence text, int newCursorPosition) {
                finishComposingText();
                return commitText(text, newCursorPosition);
            }
        };

        TinyAsrEditorSession session = new TinyAsrEditorSession();
        session.resetForNewSession();

        String[] partialSteps = {
                "مرورگر توضیح",
                "مرورگر تازه اومده",
                "مرورگر تازه اومده که نه",
                "مرورگر تازه اومده که نکنه",
                "مرورگر تازه اومده که نه کرو",
                "مرورگر تازه اومده که نه کرومه، نه.",
                "مرورگر تازه اومده که نه کرومه، نه فاصله.",
                "مرورگر تازه اومده که نه کرومه، نه فایرفاکس.",
                "مرورگر تازه اومده که نه کرومه، نه فایرفاکس، نه.",
                "مرورگر تازه اومده که نه کرومه، نه فایرفاکس، نه صافه.",
                "مرورگر تازه اومده که نه کرومه، نه فایرفاکس، نه سافاری."
        };

        for (String step : partialSteps) {
            String json = "[{\"type\":\"partial\",\"open\":[{\"text\":\""
                    + step + "\",\"start\":0.1,\"end\":1.0}],\"tail\":[]}]";
            session.applyBatch(hostileIc, TinyAsrEventParser.parse(json), false);
            Assert.assertEquals(step, editText.getText().toString());
        }

        String finalSentence = "مرورگر تازه اومده که نه کرومه، نه فایرفاکس، نه سافاری.";
        String commitJson = "[{\"type\":\"commit\",\"words\":[{\"text\":\""
                + finalSentence + "\",\"start\":0.1,\"end\":3.0}]}]";
        session.applyBatch(hostileIc, TinyAsrEventParser.parse(commitJson), true);

        Assert.assertEquals(finalSentence, editText.getText().toString());

        String secondPartial = "[{\"type\":\"partial\",\"open\":[{\"text\":\"خیلی\",\"start\":3.1,\"end\":3.4}],\"tail\":[{\"text\":\"خوبه\",\"start\":3.4,\"end\":3.7}]}]";
        session.applyBatch(hostileIc, TinyAsrEventParser.parse(secondPartial), false);
        Assert.assertEquals(finalSentence + " خیلی خوبه", editText.getText().toString());

        session.cancelAndClearPartial(hostileIc);
        Assert.assertEquals(finalSentence, editText.getText().toString());

        Assert.assertTrue(session.undoLastDictation(hostileIc));
        Assert.assertEquals("", editText.getText().toString());
        Assert.assertFalse(session.isLivePartialFallbackOnly());
    }

    @Test
    public void voiceOverlayPlacementStaysFlushInsideHeaderAndFormatsCompactLanguages() {
        // Normal 144px header -> exact flush overlay (top == anchor.top, never above keyboard).
        TinyAsrVoiceOverlay.Placement normal =
                TinyAsrVoiceOverlay.computePlacement(1080, 144, 132, 192, 144);
        Assert.assertEquals(1080, normal.width);
        Assert.assertEquals(144, normal.height);
        Assert.assertEquals(-144, normal.yOffset);

        // Short header -> height clamped to minHeight, but yOffset stays -headerHeight so extra px go DOWN.
        TinyAsrVoiceOverlay.Placement shortHeader =
                TinyAsrVoiceOverlay.computePlacement(1080, 110, 132, 192, 144);
        Assert.assertEquals(132, shortHeader.height);
        Assert.assertEquals(-110, shortHeader.yOffset);

        // Tall fallback anchor (e.g. full keyboard view) -> stays pinned to top edge at compact header height.
        TinyAsrVoiceOverlay.Placement tallAnchor =
                TinyAsrVoiceOverlay.computePlacement(1080, 760, 132, 192, 144);
        Assert.assertEquals(144, tallAnchor.height);
        Assert.assertEquals(-760, tallAnchor.yOffset);

        // Compact language labels in Persian & non-Persian UI.
        Assert.assertEquals("فا", TinyAsrVoiceOverlay.formatCompactLanguageCode("fa", true));
        Assert.assertEquals("خودکار", TinyAsrVoiceOverlay.formatCompactLanguageCode("Auto", true));
        Assert.assertEquals("ع", TinyAsrVoiceOverlay.formatCompactLanguageCode("ar-EG", true));
        Assert.assertEquals("EN", TinyAsrVoiceOverlay.formatCompactLanguageCode("en-US", true));
        Assert.assertEquals("FA", TinyAsrVoiceOverlay.formatCompactLanguageCode("fa-IR", false));
        Assert.assertEquals("Auto", TinyAsrVoiceOverlay.formatCompactLanguageCode("Auto", false));
        Assert.assertEquals("ZH", TinyAsrVoiceOverlay.formatCompactLanguageCode("zh-Hans", false));
    }

    @Test
    public void voiceOverlayShowsInHeaderAndTogglesInPlaceSecondaryModeCleanly() {
        GboardPatchesSettingsActivity activity = Robolectric.buildActivity(
                GboardPatchesSettingsActivity.class).setup().get();
        android.widget.FrameLayout header = new android.widget.FrameLayout(activity);
        header.setLayoutParams(new android.view.ViewGroup.LayoutParams(1080, 144));
        activity.setContentView(header);
        header.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(144, android.view.View.MeasureSpec.EXACTLY));
        header.layout(0, 0, 1080, 144);

        TinyAsrVoiceOverlay overlay = new TinyAsrVoiceOverlay(activity, new TinyAsrVoiceOverlay.Callbacks() {
            @Override public void onStopRequested() { }
            @Override public void onCancelRequested() { }
            @Override public void onSwitchLanguageRequested() { }
            @Override public void onSwitchToGboardRequested() { }
            @Override public void onUndoRequested() { }
            @Override public void onOpenSettingsRequested() { }
        });

        Assert.assertTrue("Overlay must show when anchored to attached header view",
                overlay.show(header, "fa", false));
        Assert.assertTrue(overlay.isShowing());
        Assert.assertFalse(overlay.isSecondaryModeActive());
        Assert.assertFalse(overlay.isFallbackPreviewActive());

        overlay.setSecondaryMode(true);
        Assert.assertTrue(overlay.isSecondaryModeActive());

        overlay.setBusyState(true);
        Assert.assertFalse("Busy state must return overlay to primary row", overlay.isSecondaryModeActive());

        overlay.updateFallbackPreview("سلام تست");
        Assert.assertTrue(overlay.isFallbackPreviewActive());
        overlay.updateStatus("گوش دادن…");
        Assert.assertFalse(overlay.isFallbackPreviewActive());

        overlay.updateLanguage("en");
        overlay.updateUndoVisible(true);
        overlay.updateAudioLevel(0.75f);

        overlay.dismiss();
        Assert.assertFalse(overlay.isShowing());
    }

    @Test
    public void advancedSettingsRootScreenExposesTinyAsrToggleAndSubpageNavigation() throws Exception {
        GboardPatchesSettingsActivity activity = Robolectric.buildActivity(
                GboardPatchesSettingsActivity.class).setup().get();

        Method buildRootScreen = GboardPatchesSettingsActivity.class
                .getDeclaredMethod("buildRootScreen");
        buildRootScreen.setAccessible(true);
        GboardPatchesSettingsContract.Screen screen =
                (GboardPatchesSettingsContract.Screen) buildRootScreen.invoke(activity);

        boolean foundToggle = false;
        boolean foundNavigation = false;
        for (GboardPatchesSettingsContract.Section section : screen.getSections()) {
            for (GboardPatchesSettingsContract.Row row : section.getItems()) {
                String title = String.valueOf(row.getTitle());
                if (title.contains("TinyASR")) {
                    if (row instanceof GboardPatchesSettingsContract.ToggleRow) {
                        foundToggle = true;
                    } else if (row instanceof GboardPatchesSettingsContract.NavigationRow) {
                        foundNavigation = true;
                    }
                }
            }
        }
        Assert.assertTrue("Root Advanced Settings must expose TinyASR quick toggle", foundToggle);
        Assert.assertTrue("Root Advanced Settings must expose TinyASR full settings navigation", foundNavigation);
    }

    @Test
    public void parsesCommitPartialAndTinyparReplaceEventsAccurately() {
        String streamJson = "["
                + "{\"type\":\"commit\",\"words\":["
                + "{\"text\":\"سلام،\",\"start\":0.10,\"end\":0.40},"
                + "{\"text\":\"خوبی؟\",\"start\":0.45,\"end\":0.80}"
                + "]},"
                + "{\"type\":\"partial\",\"open\":[{\"text\":\"امروز\",\"start\":0.90,\"end\":1.10}],"
                + "\"tail\":[{\"text\":\"هوا\",\"start\":1.12,\"end\":1.30}]}"
                + "]";

        TinyAsrEventParser.ParsedBatch batch = TinyAsrEventParser.parse(streamJson);
        Assert.assertFalse(batch.hasReplace);
        Assert.assertEquals(2, batch.committedWords.size());
        Assert.assertEquals("سلام، خوبی؟", TinyAsrEventParser.formatWords(batch.committedWords, false));
        Assert.assertEquals(" سلام، خوبی؟", TinyAsrEventParser.formatWords(batch.committedWords, true));
        Assert.assertTrue(batch.hasPartial);
        Assert.assertEquals(" امروز هوا",
                TinyAsrEventParser.formatPartial(batch.partialOpen, batch.partialTail, true));

        String replaceJson = "[{\"type\":\"replace\",\"words\":["
                + "{\"text\":\"پاراگراف\",\"start\":0.1,\"end\":0.3},"
                + "{\"text\":\"اول.\",\"start\":0.3,\"end\":0.5},"
                + "{\"text\":\"\\n\\n\",\"start\":0.5,\"end\":0.5,\"join\":true},"
                + "{\"text\":\"پاراگراف\",\"start\":0.6,\"end\":0.8},"
                + "{\"text\":\"دوم.\",\"start\":0.8,\"end\":1.0}"
                + "]}]";

        TinyAsrEventParser.ParsedBatch replaced = TinyAsrEventParser.parse(replaceJson);
        Assert.assertTrue(replaced.hasReplace);
        Assert.assertEquals("پاراگراف اول.\n\nپاراگراف دوم.",
                TinyAsrEventParser.formatWords(replaced.replacedWords, false));
    }

    @Test
    public void handlesJoinedTokensWithoutSpuriousSpaces() {
        List<TinyAsrEventParser.WordToken> tokens = Arrays.asList(
                new TinyAsrEventParser.WordToken("می", false),
                new TinyAsrEventParser.WordToken("\u200Cروم", true),
                new TinyAsrEventParser.WordToken("خانه.", false));
        Assert.assertEquals("می\u200Cروم خانه.", TinyAsrEventParser.formatWords(tokens, false));
    }

    @Test
    public void normalizesLanguageTagsAndMapsCatalogSpecs() {
        Assert.assertEquals("fa", TinyAsrModelCatalog.normalizeLanguageCode("fa-IR"));
        Assert.assertEquals("fa", TinyAsrModelCatalog.normalizeLanguageCode("fa_IR"));
        Assert.assertEquals("en", TinyAsrModelCatalog.normalizeLanguageCode("en-US"));
        Assert.assertEquals("ku-Sorani", TinyAsrModelCatalog.normalizeLanguageCode("ckb-IQ"));
        Assert.assertEquals("zh-Hant", TinyAsrModelCatalog.normalizeLanguageCode("zh-TW"));
        Assert.assertEquals("zh-Hans", TinyAsrModelCatalog.normalizeLanguageCode("zh-CN"));
        Assert.assertEquals("he", TinyAsrModelCatalog.normalizeLanguageCode("iw-IL"));
        Assert.assertEquals("id", TinyAsrModelCatalog.normalizeLanguageCode("in-ID"));
        Assert.assertEquals("ar-EG", TinyAsrModelCatalog.normalizeLanguageCode("ar-EG"));

        TinyAsrModelCatalog.ModelSpec faSpec = TinyAsrModelCatalog.findBestSpecForLanguage("fa-IR");
        Assert.assertNotNull(faSpec);
        Assert.assertEquals("fa.tzf", faSpec.fileName);
        Assert.assertTrue(faSpec.bundledByDefault);

        TinyAsrModelCatalog.ModelSpec enSpec = TinyAsrModelCatalog.findBestSpecForLanguage("en-US");
        Assert.assertNotNull(enSpec);
        Assert.assertEquals("en-ru-uk.tzf", enSpec.fileName);
        Assert.assertFalse(enSpec.bundledByDefault);
    }

    @Test
    public void verifiesCatalogIntegrityDigestsPinnedCommitAndFixedHuggingFaceUrls() {
        for (TinyAsrModelCatalog.ModelSpec spec : TinyAsrModelCatalog.allModels()) {
            TinyAsrModelCatalog.AssetIntegrity integrity =
                    TinyAsrModelCatalog.integrityForAsset(spec.gzFileName());
            Assert.assertNotNull("Missing integrity digest for " + spec.gzFileName(), integrity);
            Assert.assertEquals(64, integrity.hfSha256.length());
            Assert.assertEquals(40, integrity.gitBlobSha1.length());
            Assert.assertTrue(integrity.hfBytes > 0L);
            Assert.assertTrue(integrity.ghBytes > 0L);
        }
        Assert.assertNotNull(TinyAsrModelCatalog.integrityForAsset(TinyAsrModelCatalog.VAD_GZ_NAME));
        Assert.assertNotNull(TinyAsrModelCatalog.integrityForAsset(TinyAsrModelCatalog.PARA_GZ_NAME));
        Assert.assertNotNull(TinyAsrModelCatalog.integrityForAsset(TinyAsrModelCatalog.TINYLID_GZ_NAME));

        List<String> urls = TinyAsrModelCatalog.downloadUrlsForAsset("fa.tzf.gz", "");
        Assert.assertTrue(urls.get(0).contains(TinyAsrModelCatalog.UPSTREAM_COMMIT));
        Assert.assertTrue(urls.get(1).contains("huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/fa.tzf.gz"));
    }

    @Test
    public void enforcesHttpsAndLanOnlyHttpMirrorSecurityPolicy() {
        Assert.assertTrue(TinyAsrModelCatalog.isAllowedMirrorUrl("https://mirror.example.com/tinyasr/models"));
        Assert.assertTrue(TinyAsrModelCatalog.isAllowedMirrorUrl("http://192.168.1.50:8080/models"));
        Assert.assertTrue(TinyAsrModelCatalog.isAllowedMirrorUrl("http://10.0.0.2/models"));
        Assert.assertTrue(TinyAsrModelCatalog.isAllowedMirrorUrl("http://172.16.5.10/models"));
        Assert.assertTrue(TinyAsrModelCatalog.isAllowedMirrorUrl("http://localhost:8000/models"));
        Assert.assertTrue(TinyAsrModelCatalog.isAllowedMirrorUrl("http://127.0.0.1:9000/models"));
        Assert.assertTrue(TinyAsrModelCatalog.isAllowedMirrorUrl("http://nas.local/tinyasr"));

        Assert.assertFalse(TinyAsrModelCatalog.isAllowedMirrorUrl("http://evil.example.com/models"));
        Assert.assertFalse(TinyAsrModelCatalog.isAllowedMirrorUrl("http://8.8.8.8/models"));
        Assert.assertFalse(TinyAsrModelCatalog.isAllowedMirrorUrl("http://172.32.0.1/models"));
        Assert.assertFalse(TinyAsrModelCatalog.isAllowedMirrorUrl("ftp://mirror.example.com/models"));
        Assert.assertFalse(TinyAsrModelCatalog.isAllowedMirrorUrl("javascript:alert(1)"));
        Assert.assertFalse(TinyAsrModelCatalog.isAllowedMirrorUrl("https://mirror.example.com/has space"));
    }

    @Test
    public void searchesModelsAcrossPersianEnglishAndLanguageCodes() {
        List<TinyAsrModelCatalog.ModelSpec> persian = TinyAsrModelCatalog.searchModels("فارسی");
        Assert.assertEquals(1, persian.size());
        Assert.assertEquals("fa.tzf", persian.get(0).fileName);

        List<TinyAsrModelCatalog.ModelSpec> arabic = TinyAsrModelCatalog.searchModels("ar-eg");
        Assert.assertEquals(1, arabic.size());
        Assert.assertEquals("ar.tzf", arabic.get(0).fileName);

        List<TinyAsrModelCatalog.ModelSpec> all = TinyAsrModelCatalog.searchModels("");
        Assert.assertEquals(TinyAsrModelCatalog.allModels().size(), all.size());
    }

    @Test
    public void resumesInterruptedDownloadWithHttpRangeAndVerifiesSha256AndRejectsTampering() throws Exception {
        // Build an incompressible gzipped TZF test payload (~128 KB) so pause/resume crosses chunks.
        byte[] rawPayload = new byte[128 * 1024];
        new java.util.Random(1337L).nextBytes(rawPayload);
        rawPayload[0] = 'T';
        rawPayload[1] = 'Z';
        rawPayload[2] = 'F';
        ByteArrayOutputStream gzBaos = new ByteArrayOutputStream();
        try (GZIPOutputStream gzos = new GZIPOutputStream(gzBaos)) {
            gzos.write(rawPayload);
        }
        byte[] gzBytes = gzBaos.toByteArray();
        String expectedSha256 = sha256Hex(gzBytes);

        TinyAsrModelCatalog.AssetIntegrity integrity = new TinyAsrModelCatalog.AssetIntegrity(
                "test.tzf.gz", gzBytes.length, expectedSha256, gzBytes.length, "");

        AtomicBoolean sawRangeHeader = new AtomicBoolean(false);
        AtomicInteger requestCount = new AtomicInteger(0);
        AtomicBoolean serveTampered = new AtomicBoolean(false);
        AtomicBoolean serverRunning = new AtomicBoolean(true);

        ServerSocket server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        Thread serverThread = new Thread(() -> {
            while (serverRunning.get()) {
                try (Socket socket = server.accept()) {
                    requestCount.incrementAndGet();
                    BufferedReader reader = new BufferedReader(
                            new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    String line;
                    long start = 0L;
                    while ((line = reader.readLine()) != null && !line.isEmpty()) {
                        if (line.toLowerCase(Locale.ROOT).startsWith("range:")) {
                            sawRangeHeader.set(true);
                            int eq = line.indexOf("bytes=");
                            if (eq >= 0) {
                                String spec = line.substring(eq + "bytes=".length()).split("-")[0].trim();
                                start = Long.parseLong(spec);
                            }
                        }
                    }
                    byte[] data = gzBytes;
                    if (serveTampered.get()) {
                        data = Arrays.copyOf(gzBytes, gzBytes.length);
                        data[data.length / 2] ^= 0x5A;
                    }
                    OutputStream out = socket.getOutputStream();
                    if (start > 0L && start < data.length) {
                        int len = (int) (data.length - start);
                        String headers = "HTTP/1.1 206 Partial Content\r\n"
                                + "ETag: \"test-etag-v1\"\r\n"
                                + "Content-Range: bytes " + start + "-" + (data.length - 1) + "/" + data.length + "\r\n"
                                + "Content-Length: " + len + "\r\n"
                                + "Connection: close\r\n\r\n";
                        out.write(headers.getBytes(StandardCharsets.US_ASCII));
                        out.write(data, (int) start, len);
                        out.flush();
                    } else {
                        String headers = "HTTP/1.1 200 OK\r\n"
                                + "ETag: \"test-etag-v1\"\r\n"
                                + "Content-Length: " + data.length + "\r\n"
                                + "Connection: close\r\n\r\n";
                        out.write(headers.getBytes(StandardCharsets.US_ASCII));
                        int pos = 0;
                        while (pos < data.length) {
                            int step = Math.min(4096, data.length - pos);
                            out.write(data, pos, step);
                            out.flush();
                            pos += step;
                            try {
                                Thread.sleep(2);
                            } catch (InterruptedException ignored) {
                            }
                        }
                    }
                } catch (IOException ignored) {
                    // Expected when client pauses mid-stream or server closes on teardown.
                }
            }
        }, "TinyAsrRangeTestServer");
        serverThread.setDaemon(true);
        serverThread.start();

        File tempDir = new File(RuntimeEnvironment.getApplication().getCacheDir(),
                "tinyasr-range-test-" + System.nanoTime());
        Assert.assertTrue(tempDir.mkdirs());
        File target = new File(tempDir, "test.tzf");
        File partFile = new File(tempDir, ".test.tzf.gz.part");
        String url = "http://127.0.0.1:" + server.getLocalPort() + "/models/test.tzf.gz";

        try {
            // Pass 1: Pause right after receiving first bytes.
            TinyAsrModelStorage.DownloadControl pauseControl = new TinyAsrModelStorage.DownloadControl();
            try {
                TinyAsrModelStorage.downloadGzipAssetFromUrls(
                        Collections.singletonList(url),
                        "test.tzf.gz",
                        target,
                        "TZF",
                        gzBytes.length,
                        integrity,
                        (pct, dl, total, status) -> {
                            if (dl > 0L) {
                                pauseControl.paused.set(true);
                            }
                        },
                        pauseControl);
                Assert.fail("Expected DownloadPausedException");
            } catch (TinyAsrModelStorage.DownloadPausedException expected) {
                Assert.assertTrue("Paused .part file must be preserved mid-download",
                        partFile.isFile() && partFile.length() > 0L && partFile.length() < gzBytes.length);
                Assert.assertFalse("Target file must not exist while paused", target.exists());
            }

            // Pass 2: Resume using HTTP Range -> 206 Partial Content -> SHA-256 verified -> unpacked.
            TinyAsrModelStorage.DownloadControl resumeControl = new TinyAsrModelStorage.DownloadControl();
            TinyAsrModelStorage.downloadGzipAssetFromUrls(
                    Collections.singletonList(url),
                    "test.tzf.gz",
                    target,
                    "TZF",
                    gzBytes.length,
                    integrity,
                    null,
                    resumeControl);

            Assert.assertTrue("Second attempt must send HTTP Range header", sawRangeHeader.get());
            Assert.assertTrue("Target unpacked .tzf must exist", target.isFile());
            Assert.assertEquals(rawPayload.length, target.length());
            Assert.assertFalse(".part file must be deleted after completion", partFile.exists());

            // Pass 3: Tampered payload must fail SHA-256 verification and never overwrite target.
            File tamperedTarget = new File(tempDir, "tampered.tzf");
            serveTampered.set(true);
            try {
                TinyAsrModelStorage.downloadGzipAssetFromUrls(
                        Collections.singletonList(url),
                        "test.tzf.gz",
                        tamperedTarget,
                        "TZF",
                        gzBytes.length,
                        integrity,
                        null,
                        new TinyAsrModelStorage.DownloadControl());
                Assert.fail("Expected integrity failure on tampered download");
            } catch (IOException expected) {
                Assert.assertTrue(expected.getMessage().contains("Integrity check failed"));
                Assert.assertFalse(tamperedTarget.exists());
                Assert.assertFalse(partFile.exists());
            }
        } finally {
            serverRunning.set(false);
            try {
                server.close();
            } catch (IOException ignored) {
            }
            File[] files = tempDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
            //noinspection ResultOfMethodCallIgnored
            tempDir.delete();
        }
    }

    @Test
    public void adaptiveSilenceTrackerAdaptsToAmbientNoiseAndHonorsEou() {
        long t0 = 1_000L;
        TinyAsrEngine.AdaptiveSilenceTracker tracker = new TinyAsrEngine.AdaptiveSilenceTracker(5, t0);

        // Feed steady ambient fan noise (RMS=0.020) without speech events; noise floor adapts upward.
        TinyAsrEventParser.ParsedBatch empty = TinyAsrEventParser.parse("[]");
        for (int i = 1; i <= 40; i++) {
            tracker.onChunkProcessed(0.020f, empty, t0 + i * 160L);
        }
        Assert.assertTrue("Adaptive threshold should rise above baseline", tracker.currentSpeechThreshold() >= 0.015f);

        // Speech activity arrives, followed by open EOU (p=0.2 -> speaker mid-thought).
        TinyAsrEventParser.ParsedBatch speech = TinyAsrEventParser.parse(
                "[{\"type\":\"partial\",\"open\":[{\"text\":\"سلام\"}],\"tail\":[]},{\"type\":\"eou\",\"at\":1.0,\"p\":0.2}]");
        long tSpeech = 10_000L;
        tracker.onChunkProcessed(0.05f, speech, tSpeech);
        // At +5.5s (past 5s limit, within +2s mid-thought grace) -> should NOT auto-stop yet!
        Assert.assertFalse(tracker.shouldAutoStop(tSpeech + 5_500L));
        // At +7.1s (past 5s + 2s grace) -> should auto-stop!
        Assert.assertTrue(tracker.shouldAutoStop(tSpeech + 7_100L));

        // Now EOU confirms end of turn (p=0.92 -> finished sentence).
        TinyAsrEventParser.ParsedBatch finished = TinyAsrEventParser.parse(
                "[{\"type\":\"commit\",\"words\":[{\"text\":\"سلام.\"}]},{\"type\":\"eou\",\"at\":2.0,\"p\":0.92}]");
        long tDone = 20_000L;
        tracker.onChunkProcessed(0.04f, finished, tDone);
        Assert.assertFalse(tracker.shouldAutoStop(tDone + 4_500L));
        Assert.assertTrue(tracker.shouldAutoStop(tDone + 5_100L));
    }

    @Test
    public void selectsSpokenLanguageViaTinyLidAndFallsBackOnLowConfidence() {
        File faFile = new File("/tmp/fa.tzf");
        File enFile = new File("/tmp/en-ru-uk.tzf");
        TinyAsrModelStorage.InstalledModel faModel = new TinyAsrModelStorage.InstalledModel(
                faFile, "fa.tzf", "Persian", Collections.singletonList("fa"), 35_000_000L, true, false);
        TinyAsrModelStorage.InstalledModel enModel = new TinyAsrModelStorage.InstalledModel(
                enFile, "en-ru-uk.tzf", "English", Arrays.asList("en", "ru", "uk"), 33_000_000L, false, false);

        TinyAsrModelStorage.ResolvedModel faCand = new TinyAsrModelStorage.ResolvedModel(faModel, "fa");
        TinyAsrModelStorage.ResolvedModel enCand = new TinyAsrModelStorage.ResolvedModel(enModel, "en");
        List<TinyAsrModelStorage.ResolvedModel> candidates = Arrays.asList(faCand, enCand);

        List<TinyAsrEngine.AudioChunk> chunks = Collections.singletonList(
                new TinyAsrEngine.AudioChunk(new float[1600], 1600, 0.05f, false));

        // High confidence "en" -> switches to English model.
        TinyAsrNative.setBridgeForTesting(new StubBridge("en", 0.92f));
        TinyAsrModelStorage.ResolvedModel picked =
                TinyAsrEngine.selectModelViaTinyLid(42L, chunks, 1600, candidates, faCand);
        Assert.assertNotNull(picked);
        Assert.assertEquals("en", picked.exactLanguageCode);
        Assert.assertEquals("en-ru-uk.tzf", picked.model.fileName);

        // Low confidence "en" (0.08) -> falls back safely to faCand.
        TinyAsrNative.setBridgeForTesting(new StubBridge("en", 0.08f));
        TinyAsrModelStorage.ResolvedModel fallback =
                TinyAsrEngine.selectModelViaTinyLid(42L, chunks, 1600, candidates, faCand);
        Assert.assertNotNull(fallback);
        Assert.assertEquals("fa", fallback.exactLanguageCode);
    }

    @Test
    public void assemblesContextBiasingWithCustomVocabAndPreCursorText() {
        TinyAsrEngine.ContextBiasing biasing = TinyAsrRuntime.assembleContextBiasing(
                "PixelBoard, TinyASR, کوبرنتیز",
                "Telegram",
                "سلام\n  می\u200Cخواستم   درباره\u0001 پروژه صحبت کنم",
                "Message");

        Assert.assertTrue(biasing.hasContent());
        Assert.assertEquals("PixelBoard, TinyASR, کوبرنتیز Telegram", biasing.title);
        Assert.assertEquals("سلام می\u200Cخواستم درباره پروژه صحبت کنم", biasing.description);
        Assert.assertEquals("Message", biasing.caption);
    }

    @Test
    public void sanitizesModelFileNamesAgainstPathTraversal() {
        Assert.assertEquals("fa.tzf", TinyAsrModelStorage.sanitizeTzfFileName("fa.tzf.gz"));
        Assert.assertEquals("en-ru-uk.tzf", TinyAsrModelStorage.sanitizeTzfFileName("/Downloads/en-ru-uk.tzf.gz"));
        Assert.assertNull(TinyAsrModelStorage.sanitizeTzfFileName("../evil.tzf"));
        Assert.assertNull(TinyAsrModelStorage.sanitizeTzfFileName("not_a_model.bin"));
        Assert.assertNull(TinyAsrModelStorage.sanitizeTzfFileName("bad name.tzf"));
    }

    @Test
    public void mapsSpacebarLabelsAccurately() {
        Assert.assertEquals("fa", TinyAsrRuntime.mapSpacebarLabelToLanguage("فارسی"));
        Assert.assertEquals("fa", TinyAsrRuntime.mapSpacebarLabelToLanguage("Persian"));
        Assert.assertEquals("en", TinyAsrRuntime.mapSpacebarLabelToLanguage("English (US)"));
        Assert.assertEquals("ar", TinyAsrRuntime.mapSpacebarLabelToLanguage("العربية"));
        Assert.assertEquals("tr", TinyAsrRuntime.mapSpacebarLabelToLanguage("Türkçe"));
    }

    @Test
    public void persistsSettingsCalculatesStorageAndRendersUpgradedSettingsScreen() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Assert.assertTrue(TinyAsrSettings.isTinyAsrEngineSelected(context));
        Assert.assertTrue(TinyAsrSettings.isFallbackToGboardEnabled(context));
        Assert.assertEquals(TinyAsrSettings.LANG_AUTO, TinyAsrSettings.getPreferredLanguage(context));
        Assert.assertEquals(TinyAsrSettings.DEFAULT_SILENCE_TIMEOUT_SEC, TinyAsrSettings.getSilenceTimeoutSec(context));
        Assert.assertEquals(TinyAsrSettings.BEAM_ACCURATE, TinyAsrSettings.getBeamWidth(context));
        Assert.assertTrue(TinyAsrSettings.isParagraphingEnabled(context));
        Assert.assertEquals(TinyAsrSettings.AUDIO_FOCUS_DUCK, TinyAsrSettings.getAudioFocusMode(context));
        Assert.assertTrue(TinyAsrSettings.isNoiseSuppressionEnabled(context));

        TinyAsrSettings.setAudioFocusMode(context, TinyAsrSettings.AUDIO_FOCUS_PAUSE);
        Assert.assertEquals(TinyAsrSettings.AUDIO_FOCUS_PAUSE, TinyAsrSettings.getAudioFocusMode(context));
        TinyAsrSettings.setAudioFocusMode(context, "unknown_value");
        Assert.assertEquals(TinyAsrSettings.AUDIO_FOCUS_DUCK, TinyAsrSettings.getAudioFocusMode(context));

        TinyAsrSettings.setNoiseSuppressionEnabled(context, false);
        Assert.assertFalse(TinyAsrSettings.isNoiseSuppressionEnabled(context));
        TinyAsrSettings.setNoiseSuppressionEnabled(context, true);

        TinyAsrSettings.setCustomVocabulary(context, "  PixelBoard, TinyASR  ");
        Assert.assertEquals("PixelBoard, TinyASR", TinyAsrSettings.getCustomVocabulary(context));

        TinyAsrSettings.setVoiceEngine(context, TinyAsrSettings.ENGINE_GBOARD);
        Assert.assertFalse(TinyAsrSettings.isTinyAsrEngineSelected(context));
        TinyAsrSettings.setVoiceEngine(context, TinyAsrSettings.ENGINE_TINYASR);
        Assert.assertTrue(TinyAsrSettings.isTinyAsrEngineSelected(context));

        TinyAsrSettings.setSilenceTimeoutSec(context, 999);
        Assert.assertEquals(TinyAsrSettings.MAX_SILENCE_TIMEOUT_SEC, TinyAsrSettings.getSilenceTimeoutSec(context));
        TinyAsrSettings.setSilenceTimeoutSec(context, -5);
        Assert.assertEquals(0, TinyAsrSettings.getSilenceTimeoutSec(context));

        Assert.assertFalse(TinyAsrSettings.setCustomMirrorUrl(context, "javascript:alert(1)"));
        Assert.assertFalse(TinyAsrSettings.setCustomMirrorUrl(context, "http://public.example.com/models"));
        Assert.assertTrue(TinyAsrSettings.setCustomMirrorUrl(context, "http://192.168.1.20:8080/models"));
        Assert.assertTrue(TinyAsrSettings.setCustomMirrorUrl(context, "https://mirror.example.com/models"));
        Assert.assertEquals("https://mirror.example.com/models", TinyAsrSettings.getCustomMirrorUrl(context));

        // Verify storage calculation & orphan temp cleanup.
        File dir = TinyAsrModelStorage.storageDir(context);
        File orphanPart = new File(dir, ".ar.tzf.gz.part");
        try (FileOutputStream fos = new FileOutputStream(orphanPart)) {
            fos.write(new byte[4096]);
        }
        TinyAsrModelStorage.StorageUsage beforeCleanup = TinyAsrModelStorage.calculateStorageUsage(context);
        Assert.assertTrue(beforeCleanup.tempBytes >= 4096L);
        long reclaimed = TinyAsrModelStorage.cleanupTemporaryFiles(context);
        Assert.assertTrue(reclaimed >= 4096L);
        Assert.assertFalse(orphanPart.exists());

        // Verify upgraded TinyAsrSettingsFeature renders all key new controls cleanly.
        TinyAsrSettingsFeature feature = new TinyAsrSettingsFeature(context);
        GboardPatchesSettingsContract.Screen screen = feature.buildScreen(
                new GboardPatchesSettingsContract.FeatureHost() {
                    @Override
                    public Context getContext() {
                        return context;
                    }

                    @Override
                    public void submit(GboardPatchesSettingsContract.Intent intent) {
                    }
                });
        StringBuilder titles = new StringBuilder();
        for (GboardPatchesSettingsContract.Section section : screen.getSections()) {
            for (GboardPatchesSettingsContract.Row row : section.getItems()) {
                titles.append(row.getTitle()).append('\n');
            }
        }
        String allTitles = titles.toString();
        Assert.assertTrue(allTitles.contains("TinyLID"));
        Assert.assertTrue(allTitles.contains("vocabulary") || allTitles.contains("واژه‌نامه"));
        Assert.assertTrue(allTitles.contains("media") || allTitles.contains("پس‌زمینه"));
        Assert.assertTrue(allTitles.contains("storage") || allTitles.contains("ذخیره‌سازی"));
        Assert.assertTrue(allTitles.contains("dictation test") || allTitles.contains("تست زنده"));
        Assert.assertEquals("██████░░░░", TinyAsrSettingsFeature.buildProgressBar(62));
        Assert.assertEquals("██████████", TinyAsrSettingsFeature.buildProgressBar(100));
    }

    @Test
    public void searchableChoiceAndSettingsDialogsShowReliablyAndFilterLive() {
        GboardPatchesSettingsActivity activity = Robolectric.buildActivity(
                GboardPatchesSettingsActivity.class).setup().get();

        // 1. Live searchable language catalog dialog must open and filter rows immediately.
        TinyAsrSettingsFeature feature = new TinyAsrSettingsFeature(activity);
        GboardPatchesSettingsContract.Screen screen = feature.buildScreen(activity);
        GboardPatchesSettingsContract.CommandRow searchDownloadRow = null;
        for (GboardPatchesSettingsContract.Section section : screen.getSections()) {
            for (GboardPatchesSettingsContract.Row row : section.getItems()) {
                String title = String.valueOf(row.getTitle());
                if ((title.contains("Search") || title.contains("جستجو"))
                        && row instanceof GboardPatchesSettingsContract.CommandRow) {
                    searchDownloadRow = (GboardPatchesSettingsContract.CommandRow) row;
                    break;
                }
            }
        }
        Assert.assertNotNull("Search & download row must exist", searchDownloadRow);
        searchDownloadRow.getAction().run();

        Dialog latest = ShadowDialog.getLatestDialog();
        Assert.assertNotNull("Search & download dialog must actually appear on click", latest);
        Assert.assertTrue("Dialog must be showing", latest.isShowing());
        Assert.assertTrue(latest instanceof AlertDialog);

        // Locate the live search EditText and ListView inside the dialog and verify live filtering.
        EditText searchBox = findFirstViewOfType(latest.getWindow().getDecorView(), EditText.class);
        ListView listView = findFirstViewOfType(latest.getWindow().getDecorView(), ListView.class);
        Assert.assertNotNull("Searchable dialog must contain live search EditText", searchBox);
        Assert.assertNotNull("Searchable dialog must contain language ListView", listView);
        Assert.assertEquals(TinyAsrModelCatalog.allModels().size(), listView.getAdapter().getCount());

        searchBox.setText("فارسی");
        Assert.assertEquals(1, listView.getAdapter().getCount());

        searchBox.setText("en-ru-uk");
        Assert.assertEquals(1, listView.getAdapter().getCount());

        latest.dismiss();

        // 2. Choice dialog (Main microphone engine) must open reliably.
        activity.showChoiceDialog(
                "Engine",
                new String[]{"TinyASR Offline", "Gboard / Rambler"},
                new String[]{"tinyasr", "gboard"},
                "tinyasr",
                null,
                null,
                chosen -> { });
        AlertDialog choiceDialog = ShadowAlertDialog.getLatestAlertDialog();
        Assert.assertNotNull("Choice dialog must appear", choiceDialog);
        Assert.assertTrue(choiceDialog.isShowing());
        choiceDialog.dismiss();

        // 3. Text input dialog (Custom vocabulary / mirror) must open reliably.
        activity.showTextInputDialog("Custom vocabulary", "PixelBoard", "", val -> { });
        AlertDialog textDialog = ShadowAlertDialog.getLatestAlertDialog();
        Assert.assertNotNull("Text input dialog must appear", textDialog);
        Assert.assertTrue(textDialog.isShowing());
        textDialog.dismiss();
    }

    private static <T extends android.view.View> T findFirstViewOfType(
            android.view.View root, Class<T> targetClass) {
        if (root == null) {
            return null;
        }
        if (targetClass.isInstance(root)) {
            return targetClass.cast(root);
        }
        if (root instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                T found = findFirstViewOfType(vg.getChildAt(i), targetClass);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(bytes);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format("%02x", b & 0xFF));
        }
        return sb.toString();
    }

    private static final class StubBridge implements TinyAsrNative.Bridge {
        private final String detectedLang;
        private final float detectedProb;

        StubBridge(String detectedLang, float detectedProb) {
            this.detectedLang = detectedLang;
            this.detectedProb = detectedProb;
        }

        @Override public boolean isAvailable() { return true; }
        @Override public String getLoadError() { return null; }
        @Override public int version() { return 10; }
        @Override public int pinBigCores() { return 2; }
        @Override public long loadModel(String a, String v, String p, int t, String[] e) { return 1L; }
        @Override public void freeModel(long h) { }
        @Override public int getChunkMs(long h) { return 160; }
        @Override public List<String> getModelLanguages(long h) { return Collections.singletonList("fa"); }
        @Override public long sessionNew(long m, String l, int b, boolean c, String[] e) { return 1L; }
        @Override public void sessionSetContext(long s, String t, String d, String c, float sc) { }
        @Override public String sessionPush(long s, float[] pcm, int len) { return null; }
        @Override public String sessionFinish(long s) { return null; }
        @Override public void sessionFree(long s) { }

        @Override
        public String lidDetect(long lidHandle, float[] pcm, int length, String candidatesCsv, float[] probOut) {
            if (probOut != null && probOut.length > 0) {
                probOut[0] = detectedProb;
            }
            return detectedLang;
        }
    }
}
