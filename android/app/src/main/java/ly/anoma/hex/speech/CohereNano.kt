package ly.anoma.hex.speech

import android.content.Context

/** Labs › 14-language dictation: Cohere Transcribe 2 Nano through transcribe.cpp, in libhexenglish.so, off by
 * default. It takes the 14 languages below; Whisper still dictates whatever it leaves out (translation,
 * Automatic choosing among several), Parakeet whatever neither takes (SpeechRouting), and any decode failure.
 * The library is loaded on the first load, so nothing touches it while the switch is off or has never routed a
 * dictation here; asking after [languages], [wanted] or [stop] loads nothing either. Called under
 * [SpeechModel]'s lock only, except [stop], which [SpeechModel.abort] calls from the cancelling thread. */
internal object CohereNano {
    /** The 14 languages the model card lists. */
    val languages = setOf("en", "fr", "de", "es", "it", "pt", "nl", "pl", "el", "ar", "ja", "zh", "vi", "ko")

    /** A session handle, or 0 when none is loaded. */
    private var session = 0L
    /** A load that failed for this file is not retried until the process restarts. */
    private var failed: String? = null
    @Volatile private var libraryLoaded = false

    private fun ensureLibrary() {
        if (!libraryLoaded) { System.loadLibrary("hexenglish"); libraryLoaded = true }
    }

    /** Whether a dictation in [language] goes to this model: the switch is on, the language is one it takes, and
     * its file is on the phone. The file's SHA-256 is checked at load ([loadModel]), as Parakeet's was. */
    fun wanted(app: Context, language: String, translate: Boolean) =
        SpeechPreferences(app).cohereNano && !translate && language in languages && ModelStore.cohere.installed(app) != null

    /** Loads the model ahead of a dictation, or 0 when it cannot ([lastLoadOutOfMemory] says whether memory was
     * why): the verified file once it is there, hashed once per process by [ModelStore.cohere]. */
    fun loadModel(app: Context, threads: Int): Long {
        if (session != 0L) return session
        val file = ModelStore.cohere.verified(app) ?: return 0L
        if (file.absolutePath == failed) return 0L
        session = try {
            ensureLibrary()
            load(file.absolutePath, threads)
        } catch (_: Throwable) { 0L }
        if (session == 0L) failed = file.absolutePath
        return session
    }

    /** Whether the last load ran out of memory, when the library was loaded at all. */
    val lastLoadOutOfMemory: Boolean get() = libraryLoaded && outOfMemory()

    /** [pcm]'s text in [language] (a short code), trimmed, or null when it failed, was discarded, or wrote
     * nothing. No custom words are passed: this model takes no vocabulary (hexenglish.cpp says why). */
    fun decodeText(pcm: ShortArray, count: Int, language: String, job: Long): String? {
        val handle = session
        if (handle == 0L) return null
        return decode(handle, pcm, count, language, job)?.decodeToString()?.trim()?.takeIf { it.isNotEmpty() }
    }

    /** Stops [job]'s decode, from any thread, if one is running in this library: the person discarded it. A
     * no-op until the library has been loaded, so cancelling another model's dictation loads nothing. */
    fun stop(job: Long) { if (libraryLoaded) abort(job) }

    fun unload() {
        val handle = session
        session = 0L
        if (handle != 0L && libraryLoaded) try { free(handle) } catch (_: Throwable) {}
    }

    /** A session, or 0 when it failed ([outOfMemory] says whether memory was why). */
    external fun load(file: String, threads: Int): Long
    external fun outOfMemory(): Boolean
    external fun free(handle: Long)
    /** The text as UTF-8 bytes, or null when it failed or [abort] stopped it. */
    external fun decode(handle: Long, pcm: ShortArray, count: Int, language: String, job: Long): ByteArray?
    external fun abort(job: Long)
}
