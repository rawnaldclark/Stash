package com.stash.core.addons

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test

/** Reading an extension's own settings form, and what is sent back when it is saved. */
class MornyeFormTest {
    private fun parse(text: String) = Json.parseToJsonElement(text)

    @Test fun `every kind of field is read, an unknown type is a text field and a field with no key is dropped`() {
        val fields = MornyeForm.fields(
            parse(
                """[{"key":"name","type":"text","label":"Name"},{"key":"pw","type":"password"},{"key":"otp","type":"otp"},
                {"key":"n","type":"number"},{"key":"on","type":"boolean","label":"On"},{"key":"x","type":"checkbox"},
                {"key":"r","type":"select","options":["a",{"value":"b","label":"Bee"}]},{"key":"go","type":"button","action":"login"},
                {"key":"weird","type":"colour-wheel"},{"type":"text"},"junk"]""",
            ),
        )
        assertThat(fields.map { it.key }).containsExactly("name", "pw", "otp", "n", "on", "x", "r", "go", "weird").inOrder()
        val byKey = fields.associateBy { it.key }
        assertThat(byKey.getValue("pw").secret).isTrue()
        assertThat(byKey.getValue("otp").type).isEqualTo(MornyeField.Type.PASSWORD)
        assertThat(byKey.getValue("n").type).isEqualTo(MornyeField.Type.NUMBER)
        assertThat(byKey.getValue("on").type).isEqualTo(MornyeField.Type.CHECKBOX)
        assertThat(byKey.getValue("x").type).isEqualTo(MornyeField.Type.CHECKBOX)
        assertThat(byKey.getValue("weird").type).isEqualTo(MornyeField.Type.TEXT)
        assertThat(byKey.getValue("go").action).isEqualTo("login")
        assertThat(byKey.getValue("name").label).isEqualTo("Name")
        assertThat(byKey.getValue("pw").label).isEqualTo("pw") // no label: its key
        assertThat(byKey.getValue("r").options).containsExactly(MornyeField.Option("a", "a"), MornyeField.Option("b", "Bee")).inOrder()
    }

    @Test fun `a select with no options is a text field, and a schema that is not a list gives none`() {
        assertThat(MornyeForm.fields(parse("""[{"key":"r","type":"select"}]""")).single().type).isEqualTo(MornyeField.Type.TEXT)
        assertThat(MornyeForm.fields(parse("""{"key":"r"}"""))).isEmpty()
        assertThat(MornyeForm.fields(null)).isEmpty()
    }

    @Test fun `the extension's own actions come with their label, or their key`() {
        val actions = MornyeForm.actions(parse("""[{"action":"clear","label":"Clear cache"},{"action":"sync"},{"label":"no action"}]"""))
        assertThat(actions).containsExactly(MornyeAction("clear", "Clear cache"), MornyeAction("sync", "sync")).inOrder()
    }

    @Test fun `saved values start the form as text, numbers and switches`() {
        val values = MornyeForm.values(parse("""{"region":"us","port":8080,"ratio":1.5,"on":true,"gone":null}"""))
        assertThat(values["region"]).isEqualTo("us")
        assertThat(values["port"]).isEqualTo(8080L)
        assertThat(values["ratio"]).isEqualTo(1.5)
        assertThat(values["on"]).isEqualTo(true)
    }

    @Test fun `text that looks like a number or a switch stays text, and a secret is never held`() {
        val fields = MornyeForm.fields(parse("""[{"key":"pw","type":"password"},{"key":"empty","type":"password"}]"""))
        val values = MornyeForm.values(parse("""{"code":"007","flag":"true","pw":"hunter2","empty":""}"""), fields)
        assertThat(values["code"]).isEqualTo("007")
        assertThat(values["flag"]).isEqualTo("true")
        assertThat(values["pw"]).isEqualTo(MornyeForm.Saved)
        assertThat(values["empty"]).isNull()
        assertThat(values.values.map { it.toString() }).doesNotContain("hunter2")
    }

    @Test fun `an extension's words are cut, and control and direction characters are removed`() {
        assertThat(MornyeForm.clean("a\u202Eb\u200Bc\nd")).isEqualTo("abc d")
        assertThat(MornyeForm.clean("x".repeat(1000))).hasLength(MornyeForm.TEXT_MAX)
        val field = MornyeForm.fields(parse("""[{"key":"k","label":"Na\u202Eme","description":"${"y".repeat(500)}"}]""")).single()
        assertThat(field.label).isEqualTo("Name")
        assertThat(field.help).hasLength(MornyeForm.TEXT_MAX)
        val said = MornyeForm.result(parse("""{"success":true,"message":"${"m".repeat(500)}\u202E"}"""))
        assertThat(said.message).hasLength(MornyeForm.TEXT_MAX)
    }

    @Test fun `a number field says when its text is not a number, and an emptied one is sent`() {
        val fields = MornyeForm.fields(parse("""[{"key":"port","type":"number"},{"key":"name","type":"text"}]"""))
        assertThat(MornyeForm.notANumber(fields, mapOf("port" to "abc"))?.key).isEqualTo("port")
        assertThat(MornyeForm.notANumber(fields, mapOf("port" to "12", "name" to "abc"))).isNull()
        assertThat(MornyeForm.notANumber(fields, mapOf("port" to ""))).isNull()
        assertThat(MornyeForm.toSave(fields, mapOf("port" to ""))["port"]).isEqualTo(kotlinx.serialization.json.JsonNull)
    }

    @Test fun `saving sends only what was touched, a number as a number, and a secret only when typed`() {
        val fields = MornyeForm.fields(
            parse("""[{"key":"region","type":"text"},{"key":"port","type":"number"},{"key":"on","type":"boolean"},{"key":"pw","type":"password"},{"key":"go","type":"button"}]"""),
        )
        val sent = MornyeForm.toSave(fields, mapOf("region" to "eu", "port" to "9000", "on" to true, "pw" to "", "go" to "x"))
        assertThat(sent["region"]).isEqualTo(JsonPrimitive("eu"))
        assertThat(sent["port"]).isEqualTo(JsonPrimitive(9000L))
        assertThat(sent["on"]).isEqualTo(JsonPrimitive(true))
        assertThat(sent).doesNotContainKey("pw") // an empty secret never replaces the saved one
        assertThat(sent).doesNotContainKey("go") // a button is not a setting
        assertThat(MornyeForm.toSave(fields, mapOf("pw" to "s3cret"))["pw"]).isEqualTo(JsonPrimitive("s3cret"))
        // Not a number: left out, never sent as text.
        assertThat(MornyeForm.toSave(fields, mapOf("port" to "abc"))).doesNotContainKey("port")
        assertThat(MornyeForm.toSave(fields, emptyMap())).isEmpty()
    }

    @Test fun `an action's answer carries its words, its next form and a page to open`() {
        val ok = MornyeForm.result(parse("""{"success":true,"message":"Cleared"}"""))
        assertThat(ok.success).isTrue()
        assertThat(ok.message).isEqualTo("Cleared")
        val failed = MornyeForm.result(parse("""{"success":false,"error":"nope","message":"ignored"}"""))
        assertThat(failed.success).isFalse()
        assertThat(failed.message).isEqualTo("nope")
        val next = MornyeForm.result(
            parse(
                """{"success":true,"formToken":"t1","action_form":{"title":"Sign in","submit_action":"login","fields":[{"key":"email","label":"Email"}]},
                "open_auth_url":"https://x.test/auth"}""",
            ),
        )
        assertThat(next.form!!.token).isEqualTo("t1")
        assertThat(next.form!!.submitAction).isEqualTo("login")
        assertThat(next.form!!.fields.single().key).isEqualTo("email")
        assertThat(next.openPage).isEqualTo("https://x.test/auth")
        // A form with no token cannot be answered: dropped. Nothing at all is a plain success.
        assertThat(MornyeForm.result(parse("""{"action_form":{"submit_action":"x","fields":[]}}""")).form).isNull()
        assertThat(MornyeForm.result(null).success).isTrue()
    }
}
