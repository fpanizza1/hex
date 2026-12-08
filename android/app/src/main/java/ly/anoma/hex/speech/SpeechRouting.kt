package ly.anoma.hex.speech

/** The model a dictation runs on: today's ([Standard]), Labs › Parakeet's ([English], the faster one), or
 * Labs › 14-language dictation's ([Cohere]). */
internal enum class Engine { Standard, English, Cohere }

/** The dictation model the person picked in Dictation › Speech model. Its two earlier Labs switches are what the
 * picker writes: Cohere first, then Parakeet, else today's Whisper. Translate, and a language the chosen model does
 * not take, still run on Whisper. */
internal enum class DictationModel { Whisper, Parakeet, Cohere }

/** Which model a dictation runs on, decided from the options captured when the dictation started, so changing
 * the language before it finishes doesn't move it. 14-language dictation wins in its 14 languages
 * ([CohereNano.languages]) when its switch is on; Parakeet takes the 25 European languages
 * [Parakeet.languages] lists when its switch is on and this one is off or doesn't take the language; today's
 * model takes the rest. Translate stays with today's model either way: neither faster model translates (the
 * 14-language one only writes what it hears, in its own language). So does Automatic choosing among several
 * languages (Labs › Automatic listens for the language): which one was spoken is known only once today's model
 * heard it. Each switch is checked before its model's languages, so a switch that is off never touches its
 * model at all. */
internal fun engineFor(options: SpeechOptions): Engine {
    if (options.translate || options.candidates.size > 1) return Engine.Standard
    if (options.cohereNano && options.spoken.code in CohereNano.languages) return Engine.Cohere
    if (options.fastEnglish && options.spoken.code in Parakeet.languages) return Engine.English
    return Engine.Standard
}

/** Why a faster model couldn't run: no verified file (missing, or failing its SHA-256), Android short of memory
 * for it (before loading it, or its load ran out), or a load that failed otherwise. */
internal enum class Unready { NoFile, LowMemory, LoadFailed }

/** What a faster model did with a dictation. */
internal sealed interface EnglishResult {
    data class Text(val text: String) : EnglishResult
    data class Unavailable(val why: Unready) : EnglishResult
    /** It ran and failed, or the person discarded the dictation while it ran. */
    data object Failed : EnglishResult
}

/** The model that wrote a dictation, for Labs › Diagnostics' last dictation: today's, Parakeet's, 14-language
 * dictation's, or today's after the faster one that was routed to couldn't run ([Unready] says why) or failed.
 * The unprefixed values are Parakeet's, as they have always been; the Cohere-prefixed ones are the
 * 14-language model's. */
internal enum class RanOn {
    Standard, Faster, NoFile, LowMemory, LoadFailed, FasterFailed,
    Cohere, CohereNoFile, CohereLowMemory, CohereLoadFailed, CohereFailed
}

/** A dictation's text (null when it failed), the model that wrote it and, with Labs › Automatic listens for the language,
 * what it chose. */
internal data class Decoded(val text: String?, val ran: RanOn = RanOn.Standard, val choice: LanguageChoice? = null) {
    /** A shortage of memory sent it to today's model. */
    val lowMemory get() = ran == RanOn.LowMemory || ran == RanOn.CohereLowMemory
}

/** What Labs › Automatic listens for the language chose for a dictation among [candidates] (the keyboard's language first):
 * the one it was written in ([chosen], an index), each candidate's probability among them and the choice's microseconds.
 * [probabilities] is null when there was one candidate, so nothing was chosen. */
internal class LanguageChoice(val candidates: List<DictationLanguage>, val chosen: Int, val probabilities: List<Double>?,
                              val micros: Long = 0) {
    val language get() = candidates[chosen]
}

/** Runs the faster model [engine] routed to on [pcm]. When it can't, or it fails, the same audio goes to today's
 * model, so nothing said is lost; only a dictation the person discarded ([abandoned]) is not tried again. The
 * diagnostics value says which faster model it was, and why today's model wrote the text instead. */
internal fun transcribe(engine: Engine, pcm: ShortArray, count: Int, abandoned: () -> Boolean,
                        english: (ShortArray, Int) -> EnglishResult, standard: (ShortArray, Int) -> String?): Decoded {
    if (engine == Engine.Standard) return Decoded(standard(pcm, count))
    val cohere = engine == Engine.Cohere
    return when (val result = english(pcm, count)) {
        is EnglishResult.Text -> Decoded(result.text, if (cohere) RanOn.Cohere else RanOn.Faster)
        is EnglishResult.Unavailable -> Decoded(standard(pcm, count), when (result.why) {
            Unready.NoFile -> if (cohere) RanOn.CohereNoFile else RanOn.NoFile
            Unready.LowMemory -> if (cohere) RanOn.CohereLowMemory else RanOn.LowMemory
            Unready.LoadFailed -> if (cohere) RanOn.CohereLoadFailed else RanOn.LoadFailed
        })
        EnglishResult.Failed -> if (abandoned()) Decoded(null, if (cohere) RanOn.Cohere else RanOn.Faster)
            else Decoded(standard(pcm, count), if (cohere) RanOn.CohereFailed else RanOn.FasterFailed)
    }
}

/** Custom vocabulary for today's model: Whisper's initial prompt, as it has always been. The faster models take
 * the terms themselves where they take vocabulary at all (Parakeet did; the 14-language model takes none). */
internal fun whisperPrompt(vocabulary: List<String>) = vocabulary.takeIf { it.isNotEmpty() }?.joinToString(", ")

/** A dictation shows one note. The 1-minute stop ([recording]) explains words that are missing, so it wins. */
internal fun dictationNote(recording: String?, engine: String?) = recording ?: engine
