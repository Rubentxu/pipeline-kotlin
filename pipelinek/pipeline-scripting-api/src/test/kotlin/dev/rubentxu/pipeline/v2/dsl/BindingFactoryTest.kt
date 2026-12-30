package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.credentials.CertificateBindingSpec
import dev.rubentxu.pipeline.v2.domain.credentials.FileBindingSpec
import dev.rubentxu.pipeline.v2.domain.credentials.SshUserPrivateKeyBindingSpec
import dev.rubentxu.pipeline.v2.domain.credentials.StringBindingSpec
import dev.rubentxu.pipeline.v2.domain.credentials.UsernameColonPasswordBindingSpec
import dev.rubentxu.pipeline.v2.domain.credentials.UsernamePasswordBindingSpec
import dev.rubentxu.pipeline.v2.domain.credentials.ZipBindingSpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * The construction of a credential binding from its kind and fields.
 *
 * ## The guarantee under trial
 *
 * Every spelling of a binding — the public factory on the binding, the
 * factory that owns the construction, and the one entry that takes a kind
 * plus its fields — builds the same binding the direct constructor builds,
 * field for field, optional fields included. The consumer that projects the
 * flat binding onto its typed spec reads the same answer as before the
 * construction moved. A kind asked without a field it requires is refused
 * naming the kind and the field, and the refusal carries none of the values
 * that were supplied.
 *
 * ## Why the instrument is this cheap
 *
 * A binding is plain data: the rows build bindings and read them back, with
 * no store, no file and no clock. The expected values are written as direct
 * constructions, so the table compares the moved construction against the
 * shape that was there before it moved.
 */
class BindingFactoryTest {

    private val id = CredentialsId("deploy-credential")

    @Test
    fun `each public factory builds the binding its shape describes`() {
        assertEquals(
            StepSpec.CredentialsBinding(
                StepSpec.CredentialsBinding.Kind.STRING, id, variable = "TOKEN",
            ),
            StepSpec.CredentialsBinding.string("deploy-credential", "TOKEN"),
        )
        assertEquals(
            StepSpec.CredentialsBinding(
                StepSpec.CredentialsBinding.Kind.USERNAME_PASSWORD, id,
                usernameVariable = "USER", passwordVariable = "PASS",
            ),
            StepSpec.CredentialsBinding.usernamePassword("deploy-credential", "USER", "PASS"),
        )
        assertEquals(
            StepSpec.CredentialsBinding(
                StepSpec.CredentialsBinding.Kind.SSH_USER_PRIVATE_KEY, id,
                keyFileVariable = "KEY_FILE", passphraseVariable = "KEY_PASS", usernameVariable = "SSH_USER",
            ),
            StepSpec.CredentialsBinding.sshUserPrivateKey(
                "deploy-credential", "KEY_FILE", "KEY_PASS", "SSH_USER",
            ),
        )
        assertEquals(
            StepSpec.CredentialsBinding(
                StepSpec.CredentialsBinding.Kind.SSH_USER_PRIVATE_KEY, id, keyFileVariable = "KEY_FILE",
            ),
            StepSpec.CredentialsBinding.sshUserPrivateKey("deploy-credential", "KEY_FILE"),
        )
        assertEquals(
            StepSpec.CredentialsBinding(
                StepSpec.CredentialsBinding.Kind.FILE, id, variable = "SECRET_FILE",
            ),
            StepSpec.CredentialsBinding.file("deploy-credential", "SECRET_FILE"),
        )
        assertEquals(
            StepSpec.CredentialsBinding(
                StepSpec.CredentialsBinding.Kind.CERTIFICATE, id,
                keystoreVariable = "KEYSTORE", aliasVariable = "ALIAS", passwordVariable = "STORE_PASS",
            ),
            StepSpec.CredentialsBinding.certificate("deploy-credential", "KEYSTORE", "ALIAS", "STORE_PASS"),
        )
        assertEquals(
            StepSpec.CredentialsBinding(
                StepSpec.CredentialsBinding.Kind.CERTIFICATE, id, keystoreVariable = "KEYSTORE",
            ),
            StepSpec.CredentialsBinding.certificate("deploy-credential", "KEYSTORE"),
        )
        assertEquals(
            StepSpec.CredentialsBinding(StepSpec.CredentialsBinding.Kind.ZIP, id, variable = "ARCHIVE_DIR"),
            StepSpec.CredentialsBinding.zip("deploy-credential", "ARCHIVE_DIR"),
        )
        assertEquals(
            StepSpec.CredentialsBinding(
                StepSpec.CredentialsBinding.Kind.ZIP, id, variable = "ARCHIVE_DIR", passwordVariable = "ZIP_PASS",
            ),
            StepSpec.CredentialsBinding.zip("deploy-credential", "ARCHIVE_DIR", "ZIP_PASS"),
        )
        assertEquals(
            StepSpec.CredentialsBinding(
                StepSpec.CredentialsBinding.Kind.USERNAME_COLON_PASSWORD, id, variable = "PAIR",
            ),
            StepSpec.CredentialsBinding.usernameColonPassword("deploy-credential", "PAIR"),
        )
    }

    @Test
    fun `the owning factory and its kind entry build what the public factory builds`() {
        assertEquals(
            StepSpec.CredentialsBinding.string("deploy-credential", "TOKEN"),
            BindingFactory.string("deploy-credential", "TOKEN"),
        )
        assertEquals(
            StepSpec.CredentialsBinding.usernamePassword("deploy-credential", "USER", "PASS"),
            BindingFactory.create(
                StepSpec.CredentialsBinding.Kind.USERNAME_PASSWORD, id,
                BindingFields(usernameVariable = "USER", passwordVariable = "PASS"),
            ),
        )
        assertEquals(
            StepSpec.CredentialsBinding.sshUserPrivateKey("deploy-credential", "KEY_FILE", "KEY_PASS"),
            BindingFactory.create(
                StepSpec.CredentialsBinding.Kind.SSH_USER_PRIVATE_KEY, id,
                BindingFields(keyFileVariable = "KEY_FILE", passphraseVariable = "KEY_PASS"),
            ),
        )
        assertEquals(
            StepSpec.CredentialsBinding.certificate("deploy-credential", "KEYSTORE", null, "STORE_PASS"),
            BindingFactory.certificate("deploy-credential", "KEYSTORE", passwordVariable = "STORE_PASS"),
        )
        assertEquals(
            StepSpec.CredentialsBinding.zip("deploy-credential", "ARCHIVE_DIR", "ZIP_PASS"),
            BindingFactory.create(
                StepSpec.CredentialsBinding.Kind.ZIP, id,
                BindingFields(variable = "ARCHIVE_DIR", passwordVariable = "ZIP_PASS"),
            ),
        )
    }

    @Test
    fun `the consumer projection reads the same spec from every spelling`() {
        assertEquals(
            StringBindingSpec(id, "TOKEN"),
            StepSpec.CredentialsBinding.string("deploy-credential", "TOKEN").toSpec(),
        )
        assertEquals(
            UsernamePasswordBindingSpec(id, "USER", "PASS"),
            BindingFactory.usernamePassword("deploy-credential", "USER", "PASS").toSpec(),
        )
        assertEquals(
            SshUserPrivateKeyBindingSpec(id, "KEY_FILE"),
            StepSpec.CredentialsBinding.sshUserPrivateKey("deploy-credential", "KEY_FILE").toSpec(),
        )
        assertEquals(
            SshUserPrivateKeyBindingSpec(id, "KEY_FILE", "KEY_PASS", "SSH_USER"),
            BindingFactory.sshUserPrivateKey("deploy-credential", "KEY_FILE", "KEY_PASS", "SSH_USER").toSpec(),
        )
        assertEquals(
            FileBindingSpec(id, "SECRET_FILE"),
            StepSpec.CredentialsBinding.file("deploy-credential", "SECRET_FILE").toSpec(),
        )
        assertEquals(
            CertificateBindingSpec("KEYSTORE", id),
            StepSpec.CredentialsBinding.certificate("deploy-credential", "KEYSTORE").toSpec(),
        )
        assertEquals(
            CertificateBindingSpec("KEYSTORE", id, "ALIAS", "STORE_PASS"),
            BindingFactory.certificate("deploy-credential", "KEYSTORE", "ALIAS", "STORE_PASS").toSpec(),
        )
        assertEquals(
            ZipBindingSpec("ARCHIVE_DIR", id),
            StepSpec.CredentialsBinding.zip("deploy-credential", "ARCHIVE_DIR", "ZIP_PASS").toSpec(),
        )
        assertEquals(
            UsernameColonPasswordBindingSpec("PAIR", id),
            BindingFactory.usernameColonPassword("deploy-credential", "PAIR").toSpec(),
        )
    }

    @Test
    fun `a kind without a required field is refused naming the kind and the field`() {
        refused("STRING binding requires a variable name") {
            BindingFactory.create(StepSpec.CredentialsBinding.Kind.STRING, id)
        }
        refused("USERNAME_PASSWORD binding requires usernameVariable") {
            BindingFactory.create(
                StepSpec.CredentialsBinding.Kind.USERNAME_PASSWORD, id,
                BindingFields(passwordVariable = "PASS"),
            )
        }
        refused("USERNAME_PASSWORD binding requires passwordVariable") {
            BindingFactory.create(
                StepSpec.CredentialsBinding.Kind.USERNAME_PASSWORD, id,
                BindingFields(usernameVariable = "USER"),
            )
        }
        refused("USERNAME_PASSWORD binding requires usernameVariable") {
            BindingFactory.create(StepSpec.CredentialsBinding.Kind.USERNAME_PASSWORD, id)
        }
        refused("SSH_USER_PRIVATE_KEY binding requires keyFileVariable") {
            BindingFactory.create(
                StepSpec.CredentialsBinding.Kind.SSH_USER_PRIVATE_KEY, id,
                BindingFields(passphraseVariable = "KEY_PASS"),
            )
        }
        refused("FILE binding requires a variable name") {
            BindingFactory.create(StepSpec.CredentialsBinding.Kind.FILE, id)
        }
        refused("CERTIFICATE binding requires keystoreVariable") {
            BindingFactory.create(
                StepSpec.CredentialsBinding.Kind.CERTIFICATE, id,
                BindingFields(aliasVariable = "ALIAS"),
            )
        }
        refused("ZIP binding requires a variable name") {
            BindingFactory.create(
                StepSpec.CredentialsBinding.Kind.ZIP, id,
                BindingFields(passwordVariable = "ZIP_PASS"),
            )
        }
        refused("USERNAME_COLON_PASSWORD binding requires a variable name") {
            BindingFactory.create(StepSpec.CredentialsBinding.Kind.USERNAME_COLON_PASSWORD, id)
        }
    }

    @Test
    fun `a refusal carries none of the supplied values`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            BindingFactory.create(
                StepSpec.CredentialsBinding.Kind.USERNAME_PASSWORD, id,
                BindingFields(usernameVariable = "USER_SENTINEL"),
            )
        }
        assertFalse(failure.message.orEmpty().contains("deploy-credential"), "the refusal must not echo the credential id")
        assertFalse(failure.message.orEmpty().contains("USER_SENTINEL"), "the refusal must not echo a supplied variable")
    }

    @Test
    fun `a blank credential id is refused by every factory`() {
        assertThrows(IllegalArgumentException::class.java) {
            StepSpec.CredentialsBinding.string("  ", "TOKEN")
        }
        assertThrows(IllegalArgumentException::class.java) {
            BindingFactory.zip("", "ARCHIVE_DIR")
        }
    }

    private fun refused(message: String, binding: () -> StepSpec.CredentialsBinding) {
        var built: StepSpec.CredentialsBinding? = null
        val failure = assertThrows(IllegalArgumentException::class.java) { built = binding() }
        assertEquals(null, built)
        assertEquals(message, failure.message)
    }
}
