package controller.validation

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import model.ValidationMessage
import model.ValidationOutcome
import model.ValidationResponse
import org.hl7.fhir.utilities.validation.ValidationMessage.IssueSeverity
import org.hl7.fhir.utilities.validation.ValidationMessage.IssueType
import org.hl7.fhir.utilities.validation.ValidationMessage.Source
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ValidationResponseSerializationTest {

    /** An issue with three levels of nested sliceInfo below it, each message carrying html and sliceHtml. */
    private fun givenANestedSlicingHint(): ValidationMessage {
        fun message(label: String, children: List<ValidationMessage>?): ValidationMessage =
            ValidationMessage(
                Source.InstanceValidator,
                IssueType.STRUCTURE,
                "Example.item[0]",
                "message $label",
                "<p>html $label</p>",
                IssueSeverity.INFORMATION
            ).setSliceHtml("<p>sliceHtml $label</p>", children)

        val level3 = message("3", null)
        val level2 = message("2", listOf(level3))
        val level1a = message("1a", listOf(level2))
        val level1b = message("1b", null)
        return message("0", listOf(level1a, level1b))
    }

    private fun responseOf(message: ValidationMessage): ValidationResponse =
        ValidationResponse(listOf(ValidationOutcome(null, listOf(message))))

    /** Serialises [message] inside a full validation response and returns the issue's JSON object. */
    private fun serialize(config: ValidationResponseConfig, message: ValidationMessage): JsonObject {
        val gson = GsonBuilder().configureValidationMessageSerialization(config).create()
        return JsonParser.parseString(gson.toJson(responseOf(message)))
            .asJsonObject.getAsJsonArray("outcomes")[0]
            .asJsonObject.getAsJsonArray("issues")[0].asJsonObject
    }

    private fun sliceInfoDepth(message: JsonObject): Int =
        message.getAsJsonArray("sliceInfo")?.maxOfOrNull { 1 + sliceInfoDepth(it.asJsonObject) } ?: 0

    private fun allMessages(message: JsonObject): List<JsonObject> =
        listOf(message) + (message.getAsJsonArray("sliceInfo")?.flatMap { allMessages(it.asJsonObject) } ?: emptyList())

    @Test
    fun `default configuration serialises messages exactly as plain Gson does`() {
        val message = givenANestedSlicingHint()
        val response = responseOf(message)

        val configured = GsonBuilder().configureValidationMessageSerialization(ValidationResponseConfig()).create()

        assertEquals(Gson().toJson(response), configured.toJson(response))
        assertEquals(3, sliceInfoDepth(serialize(ValidationResponseConfig(), message)))
    }

    @Test
    fun `max depth 0 omits sliceInfo and keeps every other field`() {
        val json = serialize(ValidationResponseConfig(sliceInfoMaxDepth = 0), givenANestedSlicingHint())

        assertFalse(json.has("sliceInfo"))
        assertEquals("message 0", json["message"].asString)
        assertEquals("INFORMATION", json["level"].asString)
        assertEquals("Example.item[0]", json["location"].asString)
        assertEquals("<p>html 0</p>", json["html"].asString)
        assertEquals("<p>sliceHtml 0</p>", json["sliceHtml"].asString)
    }

    @Test
    fun `max depth 1 keeps the direct slice details of each issue only`() {
        val json = serialize(ValidationResponseConfig(sliceInfoMaxDepth = 1), givenANestedSlicingHint())

        assertEquals(1, sliceInfoDepth(json))
        val children = json.getAsJsonArray("sliceInfo").map { it.asJsonObject }
        assertEquals(listOf("message 1a", "message 1b"), children.map { it["message"].asString })
        children.forEach {
            assertFalse(it.has("sliceInfo"))
            assertTrue(it.has("html"))
            assertTrue(it.has("sliceHtml"))
        }
    }

    @Test
    fun `max depth at or above the actual depth keeps the whole tree`() {
        val message = givenANestedSlicingHint()
        val default = serialize(ValidationResponseConfig(), message)

        assertEquals(default, serialize(ValidationResponseConfig(sliceInfoMaxDepth = 3), message))
        assertEquals(default, serialize(ValidationResponseConfig(sliceInfoMaxDepth = 10), message))
    }

    @Test
    fun `omit html removes html and sliceHtml at every level and keeps sliceInfo`() {
        val json = serialize(ValidationResponseConfig(omitHtml = true), givenANestedSlicingHint())

        assertEquals(3, sliceInfoDepth(json))
        val messages = allMessages(json)
        assertEquals(5, messages.size)
        messages.forEach {
            assertFalse(it.has("html"))
            assertFalse(it.has("sliceHtml"))
            assertTrue(it["message"].asString.startsWith("message "))
        }
    }

    @Test
    fun `omit html combined with max depth 1`() {
        val json = serialize(ValidationResponseConfig(sliceInfoMaxDepth = 1, omitHtml = true), givenANestedSlicingHint())

        assertEquals(1, sliceInfoDepth(json))
        val messages = allMessages(json)
        assertEquals(3, messages.size)
        messages.forEach {
            assertFalse(it.has("html"))
            assertFalse(it.has("sliceHtml"))
        }
    }

    @Test
    fun `trimming does not modify the source messages`() {
        val message = givenANestedSlicingHint()

        serialize(ValidationResponseConfig(sliceInfoMaxDepth = 0, omitHtml = true), message)

        assertEquals(2, message.sliceInfo.size)
        assertEquals("<p>html 0</p>", message.html)
        assertEquals("<p>sliceHtml 0</p>", message.sliceHtml)
    }

    @Test
    fun `configuration is unlimited and keeps html when variables are unset or blank`() {
        assertEquals(ValidationResponseConfig(), ValidationResponseConfig.fromEnvironment(emptyMap()))
        assertEquals(
            ValidationResponseConfig(),
            ValidationResponseConfig.fromEnvironment(mapOf(SLICE_INFO_MAX_DEPTH_ENV_KEY to " ", OMIT_HTML_ENV_KEY to ""))
        )
        assertTrue(ValidationResponseConfig().isDefault)
    }

    @Test
    fun `configuration is read from environment variables`() {
        val config = ValidationResponseConfig.fromEnvironment(
            mapOf(SLICE_INFO_MAX_DEPTH_ENV_KEY to "1", OMIT_HTML_ENV_KEY to "TRUE")
        )

        assertEquals(ValidationResponseConfig(sliceInfoMaxDepth = 1, omitHtml = true), config)
        assertFalse(config.isDefault)
        assertNull(ValidationResponseConfig.fromEnvironment(mapOf(OMIT_HTML_ENV_KEY to "false")).sliceInfoMaxDepth)
        assertFalse(ValidationResponseConfig.fromEnvironment(mapOf(OMIT_HTML_ENV_KEY to "false")).omitHtml)
    }

    @ParameterizedTest
    @ValueSource(strings = ["-1", "one", "1.5"])
    fun `rejects a max depth that is not a non-negative integer`(value: String) {
        val exception = assertFailsWith<IllegalArgumentException> {
            ValidationResponseConfig.fromEnvironment(mapOf(SLICE_INFO_MAX_DEPTH_ENV_KEY to value))
        }

        assertEquals("$SLICE_INFO_MAX_DEPTH_ENV_KEY must be a non-negative integer", exception.message)
    }
}
