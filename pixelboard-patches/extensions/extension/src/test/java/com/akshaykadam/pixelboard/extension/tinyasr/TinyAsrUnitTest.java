package com.akshaykadam.pixelboard.extension.tinyasr;

import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.util.Arrays;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
public final class TinyAsrUnitTest {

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
    public void persistsAndValidatesSettingsCleanly() {
        android.content.Context context = RuntimeEnvironment.getApplication();
        Assert.assertTrue(TinyAsrSettings.isTinyAsrEngineSelected(context));
        Assert.assertTrue(TinyAsrSettings.isFallbackToGboardEnabled(context));
        Assert.assertEquals(TinyAsrSettings.LANG_AUTO, TinyAsrSettings.getPreferredLanguage(context));
        Assert.assertEquals(TinyAsrSettings.DEFAULT_SILENCE_TIMEOUT_SEC, TinyAsrSettings.getSilenceTimeoutSec(context));
        Assert.assertEquals(TinyAsrSettings.BEAM_ACCURATE, TinyAsrSettings.getBeamWidth(context));
        Assert.assertTrue(TinyAsrSettings.isParagraphingEnabled(context));

        TinyAsrSettings.setVoiceEngine(context, TinyAsrSettings.ENGINE_GBOARD);
        Assert.assertFalse(TinyAsrSettings.isTinyAsrEngineSelected(context));
        TinyAsrSettings.setVoiceEngine(context, TinyAsrSettings.ENGINE_TINYASR);
        Assert.assertTrue(TinyAsrSettings.isTinyAsrEngineSelected(context));

        TinyAsrSettings.setSilenceTimeoutSec(context, 999);
        Assert.assertEquals(TinyAsrSettings.MAX_SILENCE_TIMEOUT_SEC, TinyAsrSettings.getSilenceTimeoutSec(context));
        TinyAsrSettings.setSilenceTimeoutSec(context, -5);
        Assert.assertEquals(0, TinyAsrSettings.getSilenceTimeoutSec(context));

        Assert.assertFalse(TinyAsrSettings.setCustomMirrorUrl(context, "javascript:alert(1)"));
        Assert.assertTrue(TinyAsrSettings.setCustomMirrorUrl(context, "https://mirror.example.com/models"));
        Assert.assertEquals("https://mirror.example.com/models", TinyAsrSettings.getCustomMirrorUrl(context));
    }
}
