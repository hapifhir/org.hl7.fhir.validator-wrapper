package controller.validation

import com.google.gson.ExclusionStrategy
import com.google.gson.FieldAttributes
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.TypeAdapter
import com.google.gson.TypeAdapterFactory
import com.google.gson.reflect.TypeToken
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import model.ValidationMessage

internal const val SLICE_INFO_MAX_DEPTH_ENV_KEY = "VALIDATION_RESPONSE_SLICE_INFO_MAX_DEPTH"
internal const val OMIT_HTML_ENV_KEY = "VALIDATION_RESPONSE_OMIT_HTML"

private const val HTML_FIELD = "html"
private const val SLICE_HTML_FIELD = "sliceHtml"
private const val SLICE_INFO_FIELD = "sliceInfo"

/**
 * Server-level limits on how [ValidationMessage]s are serialised in API responses.
 *
 * The validation engine attaches the full record of every failed slice match to slicing hint messages as nested
 * `sliceInfo` lists, each carrying its own `html` and `sliceHtml` renderings. For a non-conformant resource validated
 * against a profile that slices a large repeating element, this tree can expand a response to hundreds of megabytes or
 * more. These settings bound the response without changing the validation result itself.
 *
 * Both settings are read from environment variables and default to today's behaviour (no trimming):
 *
 * VALIDATION_RESPONSE_SLICE_INFO_MAX_DEPTH is the number of nested `sliceInfo` levels kept under each issue. 0 omits
 * `sliceInfo` entirely, 1 keeps the direct slice details of each issue but not their own `sliceInfo`, and so on. If
 * unspecified, all levels are kept.
 *
 * VALIDATION_RESPONSE_OMIT_HTML, if "true", omits the `html` and `sliceHtml` fields of every issue at every level. The
 * plain-text `message` field is always kept. If unspecified, both fields are included.
 */
data class ValidationResponseConfig(
    val sliceInfoMaxDepth: Int? = null,
    val omitHtml: Boolean = false
) {
    init {
        require(sliceInfoMaxDepth == null || sliceInfoMaxDepth >= 0) {
            "$SLICE_INFO_MAX_DEPTH_ENV_KEY must be a non-negative integer"
        }
    }

    val isDefault: Boolean
        get() = sliceInfoMaxDepth == null && !omitHtml

    companion object {
        fun fromEnvironment(environment: Map<String, String> = System.getenv()): ValidationResponseConfig {
            val sliceInfoMaxDepth = environment[SLICE_INFO_MAX_DEPTH_ENV_KEY]?.trim()?.takeIf { it.isNotEmpty() }?.let {
                requireNotNull(it.toIntOrNull()) { "$SLICE_INFO_MAX_DEPTH_ENV_KEY must be a non-negative integer" }
            }
            val omitHtml = environment[OMIT_HTML_ENV_KEY]?.trim().equals("true", ignoreCase = true)
            return ValidationResponseConfig(sliceInfoMaxDepth, omitHtml)
        }
    }
}

/**
 * Applies [config] to every [ValidationMessage] this Gson instance serialises. With the default configuration nothing
 * is registered, so the output is unchanged. The source messages are never modified.
 */
fun GsonBuilder.configureValidationMessageSerialization(config: ValidationResponseConfig): GsonBuilder {
    val excludedFields = buildSet {
        if (config.omitHtml) {
            add(HTML_FIELD)
            add(SLICE_HTML_FIELD)
        }
        // The depth-limiting adapter writes sliceInfo itself, so the reflective serialiser must not.
        if (config.sliceInfoMaxDepth != null) {
            add(SLICE_INFO_FIELD)
        }
    }
    if (excludedFields.isNotEmpty()) {
        addSerializationExclusionStrategy(ValidationMessageFieldExclusionStrategy(excludedFields))
    }
    config.sliceInfoMaxDepth?.let { registerTypeAdapterFactory(SliceInfoDepthLimitingAdapterFactory(it)) }
    return this
}

private class ValidationMessageFieldExclusionStrategy(private val fieldNames: Set<String>) : ExclusionStrategy {
    override fun shouldSkipField(field: FieldAttributes): Boolean =
        field.declaringClass == ValidationMessage::class.java && field.name in fieldNames

    override fun shouldSkipClass(clazz: Class<*>): Boolean = false
}

/**
 * Writes each [ValidationMessage] with the reflective serialiser (which has `sliceInfo` excluded), then appends its
 * `sliceInfo` list, recursing only while the nesting depth is below [maxDepth]. Messages are streamed one at a time,
 * so the trimmed part of the tree is never rendered.
 */
private class SliceInfoDepthLimitingAdapterFactory(private val maxDepth: Int) : TypeAdapterFactory {

    override fun <T> create(gson: Gson, type: TypeToken<T>): TypeAdapter<T>? {
        if (type.rawType != ValidationMessage::class.java) {
            return null
        }
        val delegate = gson.getDelegateAdapter(this, TypeToken.get(ValidationMessage::class.java))
        val elementAdapter = gson.getAdapter(JsonElement::class.java)

        @Suppress("UNCHECKED_CAST")
        return Adapter(delegate, elementAdapter, maxDepth).nullSafe() as TypeAdapter<T>
    }

    private class Adapter(
        private val delegate: TypeAdapter<ValidationMessage>,
        private val elementAdapter: TypeAdapter<JsonElement>,
        private val maxDepth: Int
    ) : TypeAdapter<ValidationMessage>() {

        override fun write(out: JsonWriter, value: ValidationMessage) = writeMessage(out, value, 0)

        private fun writeMessage(out: JsonWriter, message: ValidationMessage, depth: Int) {
            val fields = delegate.toJsonTree(message).asJsonObject
            out.beginObject()
            for ((name, fieldValue) in fields.entrySet()) {
                out.name(name)
                elementAdapter.write(out, fieldValue)
            }
            val sliceInfo = message.sliceInfo
            if (sliceInfo != null && depth < maxDepth) {
                out.name(SLICE_INFO_FIELD)
                out.beginArray()
                for (child in sliceInfo) {
                    if (child == null) out.nullValue() else writeMessage(out, child, depth + 1)
                }
                out.endArray()
            }
            out.endObject()
        }

        override fun read(reader: JsonReader): ValidationMessage = delegate.read(reader)
    }
}
