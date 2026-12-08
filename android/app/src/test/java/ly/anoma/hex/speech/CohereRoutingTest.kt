package ly.anoma.hex.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Labs › 14-language dictation: which model a dictation runs on, ahead of Parakeet in its languages, and what
 * happens when it can't run or fails: the same audio to today's model, as Parakeet's dictations have always gone. */
class CohereRoutingTest {
    private fun options(spoken: DictationLanguage = DictationLanguage.English, fastEnglish: Boolean = false,
                        cohereNano: Boolean = true, translate: Boolean = false,
                        vocabulary: List<String> = emptyList(),
                        candidates: List<DictationLanguage> = emptyList()) =
        SpeechOptions(Style.Polished, spoken, clean = false, translate = translate, vocabulary = vocabulary,
            fastEnglish = fastEnglish, candidates = candidates, cohereNano = cohereNano)

    /** Records what each model was given, and answers as told. */
    private class Models(val faster: EnglishResult, val standard: String? = "standard text") {
        val fasterGot = mutableListOf<Pair<ShortArray, Int>>()
        val standardGot = mutableListOf<Pair<ShortArray, Int>>()
        fun run(engine: Engine, pcm: ShortArray, count: Int = pcm.size, abandoned: Boolean = false) =
            transcribe(engine, pcm, count, { abandoned },
                { audio, n -> fasterGot += audio to n; faster },
                { audio, n -> standardGot += audio to n; standard })
    }

    @Test fun itsLanguagesAreThe14TheModelCardLists() {
        assertEquals(setOf("en", "fr", "de", "es", "it", "pt", "nl", "pl", "el", "ar", "ja", "zh", "vi", "ko"),
            CohereNano.languages)
    }

    @Test fun everyCombinationOfTheSwitchesAndTheLanguages() {
        // Every language Hex dictates in, each way the two switches can stand: 14-language dictation ahead of
        // Parakeet where both take the language, Parakeet where only it takes it, today's model elsewhere.
        for (language in DictationLanguage.entries) for (fast in listOf(false, true)) for (cohere in listOf(false, true)) {
            val expected = when {
                cohere && language.code in CohereNano.languages -> Engine.Cohere
                fast && language.code in Parakeet.languages -> Engine.English
                else -> Engine.Standard
            }
            assertEquals("${language.name} fast=$fast cohere=$cohere", expected,
                engineFor(options(spoken = language, fastEnglish = fast, cohereNano = cohere)))
        }
    }

    @Test fun bothSwitchesOnThe14LanguageModelWinsWhereBothTakeTheLanguage() {
        for (language in listOf(DictationLanguage.English, DictationLanguage.French, DictationLanguage.German,
                DictationLanguage.Spanish, DictationLanguage.Italian, DictationLanguage.Portuguese,
                DictationLanguage.Dutch, DictationLanguage.Polish))
            assertEquals(language.name, Engine.Cohere,
                engineFor(options(spoken = language, fastEnglish = true, cohereNano = true)))
    }

    @Test fun aLanguageOnlyParakeetTakesStillGoesToParakeet() {
        // Русский is Parakeet's and not among the 14: with both switches on it still takes the faster English route.
        assertEquals(Engine.English, engineFor(options(spoken = DictationLanguage.Russian, fastEnglish = true)))
        // Norsk is neither's, with either or both switches on.
        assertEquals(Engine.Standard, engineFor(options(spoken = DictationLanguage.Norwegian, fastEnglish = true)))
    }

    @Test fun translateStaysWithTodaysModel() {
        assertEquals(Engine.Standard, engineFor(options(translate = true)))
        assertEquals(Engine.Standard, engineFor(options(spoken = DictationLanguage.Spanish, fastEnglish = true, translate = true)))
    }

    @Test fun automaticChoosingAmongSeveralLanguagesStaysWithTodaysModel() {
        val several = listOf(DictationLanguage.English, DictationLanguage.Spanish)
        assertEquals(Engine.Standard, engineFor(options(fastEnglish = true, candidates = several)))
        // With one candidate nothing is chosen: the dictation is today's routing, 14-language included.
        val one = options(candidates = listOf(DictationLanguage.English))
        assertEquals(Engine.Cohere, engineFor(one))
        assertEquals(listOf(DictationLanguage.English), one.languages)
    }

    @Test fun theLanguageWhenTheDictationStartedDecides() {
        val started = options(fastEnglish = true)
        assertEquals(Engine.Cohere, engineFor(started))
        assertEquals(Engine.Standard, engineFor(started.copy(spoken = DictationLanguage.Norwegian)))
        assertEquals(Engine.English, engineFor(started.copy(spoken = DictationLanguage.Russian)))
    }

    @Test fun customVocabularyDoesNotChangeTheRoute() {
        // The 14-language model takes no vocabulary (hexenglish.cpp), but the terms still route as they did, and
        // today's model still gets them as its prompt when it writes the dictation instead.
        assertEquals(Engine.Cohere, engineFor(options(vocabulary = listOf("Anomaly", "Hex"))))
        assertEquals("Anomaly, Hex", whisperPrompt(listOf("Anomaly", "Hex")))
    }

    @Test fun textFromItIsUsedAsItIs() {
        val models = Models(EnglishResult.Text("Bonjour, on se voit demain."))
        assertEquals(Decoded("Bonjour, on se voit demain.", RanOn.Cohere),
            models.run(Engine.Cohere, ShortArray(16_000)))
        assertTrue(models.standardGot.isEmpty())
        // The same answer from Parakeet's route still says Parakeet ran: diagnostics tells them apart by engine.
        val parakeet = Models(EnglishResult.Text("Bonjour, on se voit demain."))
        assertEquals(Decoded("Bonjour, on se voit demain.", RanOn.Faster),
            parakeet.run(Engine.English, ShortArray(16_000)))
    }

    @Test fun aMissingFileOrAFailedHashGoesToTodaysModelSilently() {
        // No file, or one failing its SHA-256 (refused by ModelStore.cohere.verified, then deleted so the
        // download is offered again): today's model writes it, with nothing said about it.
        val models = Models(EnglishResult.Unavailable(Unready.NoFile))
        val decoded = models.run(Engine.Cohere, ShortArray(16_000))
        assertEquals(Decoded("standard text", RanOn.CohereNoFile), decoded)
        assertFalse(decoded.lowMemory)
    }

    @Test fun shortOfMemoryTheSameAudioGoesToTodaysModel() {
        val pcm = ShortArray(48_000) { (it % 200).toShort() }
        val before = pcm.copyOf()
        val models = Models(EnglishResult.Unavailable(Unready.LowMemory))
        val decoded = models.run(Engine.Cohere, pcm)
        assertEquals(Decoded("standard text", RanOn.CohereLowMemory), decoded)
        assertTrue(decoded.lowMemory)
        assertSame(pcm, models.standardGot.single().first)
        assertEquals(48_000, models.standardGot.single().second)
        assertTrue(before.contentEquals(pcm))
    }

    @Test fun aFailedLoadGoesToTodaysModelAndSaysSo() {
        val models = Models(EnglishResult.Unavailable(Unready.LoadFailed))
        assertEquals(Decoded("standard text", RanOn.CohereLoadFailed), models.run(Engine.Cohere, ShortArray(16_000)))
        assertEquals(1, models.standardGot.size)
    }

    @Test fun aFailedDecodeTriesTodaysModel() {
        val models = Models(EnglishResult.Failed)
        assertEquals(Decoded("standard text", RanOn.CohereFailed), models.run(Engine.Cohere, ShortArray(16_000)))
        assertEquals(1, models.standardGot.size)
    }

    @Test fun aDiscardedDictationIsNotTriedAgain() {
        // ✕ stops its decode (CohereNano.stop, as hexenglish.cpp's abort callback); today's model must not start.
        val models = Models(EnglishResult.Failed)
        assertEquals(Decoded(null, RanOn.Cohere), models.run(Engine.Cohere, ShortArray(16_000), abandoned = true))
        assertTrue(models.standardGot.isEmpty())
    }

    @Test fun aMinuteLongDictationIsDecodedWhole() {
        // Hex never splits it: transcribe.cpp's own long-form chunker cuts at 35 s inside the one decode.
        val pcm = ShortArray(16_000 * 60)
        val models = Models(EnglishResult.Text("a minute of words"))
        assertEquals(Decoded("a minute of words", RanOn.Cohere), models.run(Engine.Cohere, pcm))
        assertEquals(16_000 * 60, models.fasterGot.single().second)
    }
}
