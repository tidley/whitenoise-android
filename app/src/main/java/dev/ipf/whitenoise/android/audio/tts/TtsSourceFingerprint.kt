package dev.ipf.whitenoise.android.audio.tts

import java.security.MessageDigest
import java.util.Base64

/** Identity only: do not retain a second plaintext body alongside the selected speech projection. */
internal fun ttsSourceFingerprint(text: String): String =
    Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))
