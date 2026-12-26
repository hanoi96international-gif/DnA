// Dasselbe Paket wie die gemeinsamen Dateien: Die Android-App hat ihre eigene Fassung (VocabularyReader.kt).
package de.ayutv.data.translate

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/** Liest aus tokenizer.json die Teilstücke mit ihrer Wahrscheinlichkeit (model.vocab) und die Kennung für Unbekanntes. */
internal fun readVocabulary(file: File): Vocabulary {
    val model = Json.parseToJsonElement(file.readText()).jsonObject.getValue("model").jsonObject
    val vocab = model.getValue("vocab").jsonArray
    return Vocabulary(
        pieces = vocab.map { it.jsonArray[0].jsonPrimitive.content },
        scores = vocab.map { it.jsonArray[1].jsonPrimitive.content.toFloat() },
        unkId = model["unk_id"]?.jsonPrimitive?.int ?: 1,
    )
}
