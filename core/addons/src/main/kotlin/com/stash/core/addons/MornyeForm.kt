package com.stash.core.addons

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/**
 * What an extension's own settings form is made of, read from its manifest the way the PC's Mornye screen reads it
 * (`MornyeExtensions.svelte`): a field is a text, password, number, select or checkbox, or a button that runs one of the
 * extension's actions. The manifest is someone else's, so every part is read defensively: a field with no key is dropped,
 * an unknown type is a text field, and nothing in it is ever run or loaded.
 */
data class MornyeField(
    val key: String,
    val type: Type,
    val label: String,
    val required: Boolean = false,
    /** A secret is never shown back: the form says "Saved" and takes a new value to change it. */
    val secret: Boolean = false,
    val placeholder: String? = null,
    val help: String? = null,
    val options: List<Option> = emptyList(),
    /** For a [Type.BUTTON]: the action it runs (its key when none is named). */
    val action: String? = null,
) {
    enum class Type { TEXT, PASSWORD, NUMBER, SELECT, CHECKBOX, BUTTON }

    data class Option(val value: String, val label: String)
}

/** One of the extension's own actions, from its manifest's `global_actions`. */
data class MornyeAction(val action: String, val label: String)

/** What running an action (or submitting its form) answered. */
data class MornyeActionResult(
    val success: Boolean,
    /** What to say to the person: the extension's own words. Shown, never logged. */
    val message: String?,
    /** The next form the extension asks for, with the token that ties its answer to this one. */
    val form: Form? = null,
    /** A page the extension wants opened (a sign-in); only ever opened by the verify screen, which holds it to http(s). */
    val openPage: String? = null,
) {
    data class Form(val title: String, val submitAction: String, val token: String, val fields: List<MornyeField>)
}

object MornyeForm {
    /** The fields of a manifest's `settings`. An answer that is not a list gives none. */
    fun fields(schema: JsonElement?): List<MornyeField> =
        (schema as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::field) }

    /** One field, or null when it has no key. */
    fun field(o: JsonObject): MornyeField? {
        val key = o.str("key")?.takeIf { it.isNotBlank() } ?: return null
        val rawType = o.str("type")?.lowercase().orEmpty()
        val type = when (rawType) {
            "password", "otp" -> MornyeField.Type.PASSWORD
            "number" -> MornyeField.Type.NUMBER
            "select" -> MornyeField.Type.SELECT
            "boolean", "checkbox" -> MornyeField.Type.CHECKBOX
            "button" -> MornyeField.Type.BUTTON
            else -> MornyeField.Type.TEXT
        }
        val secret = type == MornyeField.Type.PASSWORD || o.bool("secret")
        val options = ((o["options"] as? JsonArray).orEmpty()).mapNotNull { option ->
            when (option) {
                is JsonPrimitive -> option.contentOrNull?.let { MornyeField.Option(it, it) }
                is JsonObject -> option.str("value")?.let { MornyeField.Option(it, option.str("label") ?: it) }
                else -> null
            }
        }
        return MornyeField(
            key = key,
            type = if (type == MornyeField.Type.SELECT && options.isEmpty()) MornyeField.Type.TEXT else type,
            label = o.str("label")?.takeIf { it.isNotBlank() } ?: key,
            required = o.bool("required"),
            secret = secret,
            placeholder = o.str("placeholder"),
            help = o.str("description") ?: o.str("help"),
            options = options,
            action = o.str("action"),
        )
    }

    /** The extension's own actions (`global_actions`): each with its label, or its key when it has none. */
    fun actions(globalActions: JsonElement?): List<MornyeAction> =
        (globalActions as? JsonArray).orEmpty().mapNotNull { a ->
            val o = a as? JsonObject ?: return@mapNotNull null
            val action = o.str("action")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            MornyeAction(action, o.str("label")?.takeIf { it.isNotBlank() } ?: action)
        }

    /** The values the form starts with: the saved ones, as text (a password is left empty: it is never shown back). */
    fun values(saved: JsonElement?): Map<String, Any?> {
        val o = saved as? JsonObject ?: return emptyMap()
        return o.entries.associate { (k, v) ->
            k to when (v) {
                is JsonPrimitive -> v.booleanOrNull ?: v.doubleOrNull?.let { d -> if (d % 1.0 == 0.0) d.toLong() else d } ?: v.contentOrNull
                else -> null
            }
        }
    }

    /** What is sent to the extension when the form is saved: a field left untouched keeps its saved value, a secret is sent only if typed. */
    fun toSave(fields: List<MornyeField>, edited: Map<String, Any?>): JsonObject {
        val out = LinkedHashMap<String, JsonElement>()
        for (f in fields) {
            if (f.type == MornyeField.Type.BUTTON || f.key !in edited) continue
            val v = edited[f.key]
            out[f.key] = when {
                v == null -> JsonNull
                v is Boolean -> JsonPrimitive(v)
                f.type == MornyeField.Type.NUMBER -> (v.toString().trim().toDoubleOrNull())?.let { d ->
                    if (d % 1.0 == 0.0) JsonPrimitive(d.toLong()) else JsonPrimitive(d)
                } ?: continue
                f.secret && v.toString().isEmpty() -> continue // never typed: the saved secret stays
                else -> JsonPrimitive(v.toString())
            }
        }
        return JsonObject(out)
    }

    /** What an action answered. [raw] is the engine's answer; a failure with no words says so plainly. */
    fun result(raw: JsonElement?): MornyeActionResult {
        val o = raw as? JsonObject ?: return MornyeActionResult(success = true, message = null)
        val success = o["success"]?.let { (it as? JsonPrimitive)?.booleanOrNull } != false
        val form = ((o["action_form"] ?: o["byoa_form"]) as? JsonObject)?.let { f ->
            val token = o.str("formToken") ?: o.str("form_token")
            val submit = f.str("submit_action")
            if (token == null || submit == null) null
            else MornyeActionResult.Form(f.str("title").orEmpty(), submit, token, fields(f["fields"]))
        }
        val message = if (success) o.str("message") else (o.str("error") ?: o.str("message"))
        return MornyeActionResult(success, message, form, o.str("open_auth_url"))
    }

    private fun JsonObject.str(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

    private fun JsonObject.bool(name: String): Boolean = (this[name] as? JsonPrimitive)?.booleanOrNull == true
}
