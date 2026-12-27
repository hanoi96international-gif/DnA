package de.ayutv.desktop.translate

import de.ayutv.data.security.SealedStore
import de.ayutv.data.security.writeSealed
import de.ayutv.data.translate.DeepLUsage
import de.ayutv.data.translate.TranslationNames
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File

private val TEXTS = MapSerializer(String.serializer(), String.serializer())

private fun read(file: File): Map<String, String> =
    SealedStore.files.readText(file)?.let { runCatching { Json.decodeFromString(TEXTS, it) }.getOrNull() }.orEmpty()

private fun write(file: File, values: Map<String, String>) {
    file.parentFile?.mkdirs()
    file.writeSealed(Json.encodeToString(TEXTS, values))
}

/**
 * Übersetzte Zeilen eines Films und die Namen seiner Serie, verschlüsselt im Ordner der Untertitel: Beim zweiten Schauen und beim
 * Zurückspulen steht die Übersetzung sofort da. [film]: Film oder Folge mit ihrer Vorlage, [series]: Serie (sonst der Film selbst).
 */
class FilmMemory(dir: File, film: String, series: String, language: String) : LiveTranslation.Memory {
    private val lines = File(dir, "${SealedStore.files.hiddenName("zeilen $film")}.$language.lines")
    private val names = File(dir, "${SealedStore.files.hiddenName("namen $series")}.names")

    override fun lines(): Map<String, String> = read(lines)
    override fun save(lines: Map<String, String>) = write(this.lines, lines)
    override fun names(): Set<String> = SealedStore.files.readText(names)?.let(TranslationNames::decode).orEmpty()
    override fun save(names: Set<String>) {
        this.names.parentFile?.mkdirs()
        this.names.writeSealed(TranslationNames.encode(names))
    }
}

/** Verbrauch bei DeepL über das Ende von DnA-TV hinaus: eine kleine verschlüsselte Datei. */
class DeepLUsageFile(private val file: File) : DeepLUsage.Memory {
    private val values: MutableMap<String, String> by lazy { HashMap(read(file)) }

    override fun text(name: String): String = values[name].orEmpty()
    override fun number(name: String): Long = values[name]?.toLongOrNull() ?: 0L

    override fun write(texts: Map<String, String>, numbers: Map<String, Long?>) {
        values.putAll(texts)
        numbers.forEach { (name, value) -> if (value == null) values.remove(name) else values[name] = value.toString() }
        runCatching { write(file, values) }
    }
}
