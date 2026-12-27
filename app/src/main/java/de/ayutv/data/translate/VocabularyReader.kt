package de.ayutv.data.translate

import android.util.JsonReader
import java.io.File

/**
 * Liest aus tokenizer.json nur model.vocab und model.unk_id – streamend, damit 5 MB JSON auf dem Fire TV wenig Speicher kosten.
 * Die Windows-App hat ihre eigene Fassung (dort gibt es den JsonReader von Android nicht).
 */
internal fun readVocabulary(file: File): Vocabulary {
    val pieces = ArrayList<String>(64_000)
    val scores = ArrayList<Float>(64_000)
    var unk = 1
    JsonReader(file.bufferedReader()).use { reader ->
        reader.beginObject()
        while (reader.hasNext()) {
            if (reader.nextName() != "model") {
                reader.skipValue()
                continue
            }
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "unk_id" -> unk = reader.nextInt()
                    "vocab" -> {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            reader.beginArray()
                            pieces += reader.nextString()
                            scores += reader.nextDouble().toFloat()
                            while (reader.hasNext()) reader.skipValue()
                            reader.endArray()
                        }
                        reader.endArray()
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
        }
        reader.endObject()
    }
    return Vocabulary(pieces, scores, unk)
}
