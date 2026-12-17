package app.conduit.android.proto

import app.conduit.android.ui.inputPromptAnswer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InputPromptTest {

    private fun obj(raw: String) = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun `parses all five server request methods and rejects malformed payloads`() {
        val sudo = InputPromptActivity.fromServerRequest(
            "srq-1",
            "sudo",
            obj("""{"session_id":"s1","command":"apt update"}"""),
        )!!
        assertEquals(InputPromptKind.Sudo, sudo.kind)
        assertEquals("apt update", sudo.command)

        val secret = InputPromptActivity.fromServerRequest(
            "srq-2",
            "secret",
            obj("""{"session_id":"s1","env_var":"API_TOKEN","prompt":"Enter API token"}"""),
        )!!
        assertEquals(InputPromptKind.Secret, secret.kind)
        assertEquals("API_TOKEN", secret.envVar)
        assertEquals("Enter API token", secret.title)

        val unlock = InputPromptActivity.fromServerRequest(
            "srq-3",
            "vault.unlock_prompt",
            obj("""{"session_id":"s1","backend":"bitwarden","display_name":"Bitwarden"}"""),
        )!!
        assertEquals(InputPromptKind.VaultUnlock, unlock.kind)
        assertEquals("Bitwarden", unlock.displayName)

        val unlockFallback = InputPromptActivity.fromServerRequest(
            "srq-3b",
            "vault.unlock_prompt",
            obj("""{"session_id":"s1","backend":"1password"}"""),
        )!!
        assertEquals("1password", unlockFallback.displayName)

        val login = InputPromptActivity.fromServerRequest(
            "srq-4",
            "vault.save_login",
            obj("""{"session_id":"s1","origin":"https://login.getsling.com:8443/signin","site":"spoofed.example"}"""),
        )!!
        assertEquals(InputPromptKind.VaultSaveLogin, login.kind)
        assertEquals("https://login.getsling.com:8443/signin", login.origin)
        assertEquals("login.getsling.com", login.site)

        val hostlessLogin = InputPromptActivity.fromServerRequest(
            "srq-4b",
            "vault.save_login",
            obj("""{"session_id":"s1","origin":"about:blank","site":"spoofed.example"}"""),
        )!!
        assertEquals("about:blank", hostlessLogin.site)

        val code = InputPromptActivity.fromServerRequest(
            "srq-5",
            "vault.code",
            obj("""{"session_id":"s1","site":"login.getsling.com"}"""),
        )!!
        assertEquals(InputPromptKind.VaultCode, code.kind)
        assertEquals("login.getsling.com", code.site)

        // Rejected cases
        assertNull(InputPromptActivity.fromServerRequest("srq-x", "unknown", obj("""{"session_id":"s1"}""")))
        assertNull(InputPromptActivity.fromServerRequest("", "sudo", obj("""{"session_id":"s1"}""")))
        assertNull(InputPromptActivity.fromServerRequest("srq-x", "sudo", obj("""{}""")))
        assertNull(InputPromptActivity.fromServerRequest("srq-x", "vault.save_login", obj("""{"session_id":"s1","site":"x.com"}""")))
    }

    @Test
    fun `loginAnswer encodes JSON with trimmed identifier and untrimmed password`() {
        assertNull(InputPromptActivity.loginAnswer("  ", "pass"))
        assertNull(InputPromptActivity.loginAnswer("alice", "   "))
        assertEquals(
            """{"identifier":"alice@example.com","password":" my pass "}""",
            InputPromptActivity.loginAnswer(" alice@example.com ", " my pass "),
        )
        assertEquals(
            """{"identifier":"a\"b\\c","password":"p\"\\w\n1"}""",
            InputPromptActivity.loginAnswer("a\"b\\c", "p\"\\w\n1"),
        )
    }

    @Test
    fun `codeAnswer drops grouping spaces and dashes`() {
        assertEquals("123456", InputPromptActivity.codeAnswer("123 456"))
        assertEquals("AB12CD", InputPromptActivity.codeAnswer("AB-12 CD"))
        assertEquals("", InputPromptActivity.codeAnswer(" - \t "))
    }

    @Test
    fun `inputPromptAnswer validates each kind`() {
        assertNull(inputPromptAnswer(InputPromptKind.Sudo, "", "   "))
        assertEquals(" p w ", inputPromptAnswer(InputPromptKind.Sudo, "", " p w "))
        assertNull(inputPromptAnswer(InputPromptKind.VaultCode, "", " - "))
        assertEquals("482910", inputPromptAnswer(InputPromptKind.VaultCode, "", "482-910"))
        assertNull(inputPromptAnswer(InputPromptKind.VaultSaveLogin, "user", ""))
        assertEquals(
            """{"identifier":"user","password":"pw"}""",
            inputPromptAnswer(InputPromptKind.VaultSaveLogin, "user", "pw"),
        )
    }

    @Test
    fun `request cancel parses expiry event for every input prompt method`() {
        for (kind in InputPromptKind.entries) {
            val frame = obj(
                """{"type":"request.cancel","session_id":"s1","payload":{"id":"srq-9","method":"${kind.wireMethod}","reason":"timeout"}}""",
            )
            val event = Parse.event(frame) as StreamEvent.InputPromptExpired
            assertEquals("s1", event.sessionId)
            assertEquals("srq-9", event.requestId)
            assertEquals("timeout", event.reason)
        }
    }
}
