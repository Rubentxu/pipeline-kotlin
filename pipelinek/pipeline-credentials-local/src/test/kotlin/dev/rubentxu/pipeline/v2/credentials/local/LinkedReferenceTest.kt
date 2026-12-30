package dev.rubentxu.pipeline.v2.credentials.local

import dev.rubentxu.pipeline.v2.domain.CredentialsId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * [LinkedReference] decides one hop of a linked-secret chain from facts
 * already read: the reference, the kind it names and the references
 * already walked. Nothing here opens a store or a seal, and no decision
 * carries secret material — only the reference and the kind name — so the
 * table pins refusals and follows without touching a value.
 */
class LinkedReferenceTest {

    private fun id(name: String): CredentialsId = CredentialsId.from(name)

    private fun walked(count: Int): List<CredentialsId> =
        (1..count).map { id("walked-$it") }

    @Test
    fun `a secret text reference terminates the chain`() {
        val decision = LinkedReference.decide(id("target"), CredentialKinds.SECRET_TEXT, emptySet())

        assertEquals(LinkedReferenceDecision.TerminalValue, decision)
    }

    @Test
    fun `a private key reference follows its passphrase`() {
        val decision = LinkedReference.decide(id("target"), CredentialKinds.SSH_PRIVATE_KEY, emptySet())

        assertEquals(LinkedReferenceDecision.FollowSshPassphrase, decision)
    }

    @Test
    fun `a certificate reference follows its password`() {
        val decision = LinkedReference.decide(id("target"), CredentialKinds.CERTIFICATE, emptySet())

        assertEquals(LinkedReferenceDecision.FollowCertificatePassword, decision)
    }

    @Test
    fun `a reference to no credential is not found`() {
        val decision = LinkedReference.decide(id("missing"), null, emptySet())

        assertEquals(LinkedReferenceDecision.NotFound(id("missing")), decision)
    }

    @Test
    fun `a reference to a kind that cannot be resolved is a mismatch`() {
        // The decision carries the reference and the kind it actually is,
        // and nothing else: equality over the decision pins every field.
        val cases = listOf(
            CredentialKinds.USERNAME_PASSWORD to "UsernamePassword",
            CredentialKinds.SECRET_FILE to "SecretFile",
            CredentialKinds.ZIP to "Zip",
            CredentialKinds.USERNAME_COLON_PASSWORD to "UsernameColonPassword",
            99.toShort() to "an unknown kind of credential",
        )

        for ((kindId, kindName) in cases) {
            val decision = LinkedReference.decide(id("target"), kindId, emptySet())

            assertEquals(
                LinkedReferenceDecision.Mismatch(id("target"), kindName),
                decision,
                "kind $kindId was not decided as a mismatch naming $kindName",
            )
        }
    }

    @Test
    fun `a reference already walked closes the chain in walk order`() {
        val visited = linkedSetOf(id("first"), id("second"))

        val decision = LinkedReference.decide(id("second"), CredentialKinds.SECRET_TEXT, visited)

        assertEquals(
            LinkedReferenceDecision.Circular(listOf(id("first"), id("second")), id("second")),
            decision,
        )
    }

    @Test
    fun `a circular reference is reported before absence or mismatch`() {
        val visited = linkedSetOf(id("first"))

        assertEquals(
            LinkedReferenceDecision.Circular(listOf(id("first")), id("first")),
            LinkedReference.decide(id("first"), null, visited),
            "an absent circular reference was not decided as circular",
        )
        assertEquals(
            LinkedReferenceDecision.Circular(listOf(id("first")), id("first")),
            LinkedReference.decide(id("first"), CredentialKinds.ZIP, visited),
            "a mismatched circular reference was not decided as circular",
        )
    }

    @Test
    fun `a chain at the depth cap is refused before its kind is considered`() {
        val visited = walked(16).toSet()

        assertEquals(
            LinkedReferenceDecision.TooDeep,
            LinkedReference.decide(id("next"), CredentialKinds.SECRET_TEXT, visited),
            "a terminal reference at the cap was not refused for its depth",
        )
        assertEquals(
            LinkedReferenceDecision.TooDeep,
            LinkedReference.decide(id("next"), null, visited),
            "an absent reference at the cap was not refused for its depth",
        )
    }

    @Test
    fun `a circular reference at the depth cap is reported as circular`() {
        val chain = walked(15) + id("next")
        val visited = chain.toSet()

        val decision = LinkedReference.decide(id("next"), CredentialKinds.SECRET_TEXT, visited)

        assertEquals(LinkedReferenceDecision.Circular(chain, id("next")), decision)
    }

    @Test
    fun `fifteen walked references still let the next hop proceed`() {
        val visited = walked(15).toSet()

        val decision = LinkedReference.decide(id("next"), CredentialKinds.SECRET_TEXT, visited)

        assertEquals(LinkedReferenceDecision.TerminalValue, decision)
    }

    @Test
    fun `deciding a hop does not record the reference as walked`() {
        val visited = mutableSetOf(id("first"))
        val before = visited.toSet()

        LinkedReference.decide(id("next"), CredentialKinds.SECRET_TEXT, visited)
        LinkedReference.decide(id("first"), CredentialKinds.SECRET_TEXT, visited)

        assertEquals(before, visited)
    }

    @Test
    fun `a part with a reference is present`() {
        assertEquals(
            LinkedReferencePresence.Present(id("target")),
            LinkedReference.presence(id("target"), "Credential has no passphrase part"),
        )
    }

    @Test
    fun `a part without a reference is absent in the caller wording`() {
        assertEquals(
            LinkedReferencePresence.Absent("Credential has no passphrase part"),
            LinkedReference.presence(null, "Credential has no passphrase part"),
        )
    }

    @Test
    fun `only the value part is the secret text part`() {
        assertTrue(LinkedReference.isSecretTextValuePart("value"))
        assertFalse(LinkedReference.isSecretTextValuePart("password"))
        assertFalse(LinkedReference.isSecretTextValuePart("Value"))
        assertFalse(LinkedReference.isSecretTextValuePart(""))
    }
}
