package dev.rubentxu.pipeline.v2.credentials.multipart

import dev.rubentxu.pipeline.v2.credentials.spi.MaterializationKind
import dev.rubentxu.pipeline.v2.domain.CredentialsId
import dev.rubentxu.pipeline.v2.domain.credentials.Certificate
import dev.rubentxu.pipeline.v2.domain.credentials.Credential
import dev.rubentxu.pipeline.v2.domain.credentials.CredentialScope
import dev.rubentxu.pipeline.v2.domain.credentials.MaterializedCredentialDomain
import dev.rubentxu.pipeline.v2.domain.credentials.SecretFile
import dev.rubentxu.pipeline.v2.domain.credentials.SshPrivateKey
import dev.rubentxu.pipeline.v2.domain.credentials.ThrowingCredentialLinkedSecretResolver
import dev.rubentxu.pipeline.v2.domain.credentials.Zip
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The file of a file credential reaches every body that binds it.
 *
 * ## The guarantee
 * A `withCredentials` body that binds a file credential finds its material on disk, whether it is
 * the first body of the run or a later one binding the same credential.
 *
 * ## Why this is an integration test
 * The wipe at the end of a body is done by the materialization the body holds, not by the
 * materializer that created it, so the defect lives between the two: the materializer cached a
 * path the other side had already deleted. Both sides run for real here, over a directory the
 * test owns.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class FileCredentialReachesEveryBodyTest {

    @TempDir
    lateinit var scratch: Path

    private fun <T> withMaterializer(block: (CredentialMaterializer) -> T): T {
        val previous = System.getProperty("java.io.tmpdir")
        System.setProperty("java.io.tmpdir", scratch.toString())
        try {
            return CredentialMaterializer(ThrowingCredentialLinkedSecretResolver).use(block)
        } finally {
            System.setProperty("java.io.tmpdir", previous)
        }
    }

    private fun materializeTwiceAcrossABodyClose(
        credential: Credential,
        kind: MaterializationKind,
        inspect: (Path) -> Unit = {},
    ) =
        withMaterializer { materializer ->
            val first = requireNotNull(materializer.materialize(credential, kind).path)
            MaterializedCredentialDomain(first, null).close()
            val second = requireNotNull(materializer.materialize(credential, kind).path)
            assertTrue(Files.exists(second), "the second body was handed a path with nothing on disk: $second")
            inspect(second)
        }

    @Test
    fun `a secret file wiped by the first body is on disk again for the second`() {
        val bytes = "marker-of-a-secret-file".toByteArray()
        materializeTwiceAcrossABodyClose(
            SecretFile(CredentialsId("kubeconfig"), CredentialScope.GLOBAL, bytes, "kubeconfig"),
            MaterializationKind.SecretFile,
        ) { second ->
            assertArrayEquals(bytes, Files.readAllBytes(second), "the second body reads other bytes")
        }
    }

    @Test
    fun `an ssh key wiped by the first body is on disk again for the second`() {
        val id = CredentialsId("deploy-key")
        materializeTwiceAcrossABodyClose(
            SshPrivateKey(id, CredentialScope.GLOBAL, "deploy", "key-bytes".toByteArray()),
            MaterializationKind.SshPrivateKey,
        )
    }

    @Test
    fun `a certificate wiped by the first body is on disk again for the second`() {
        val id = CredentialsId("signing")
        materializeTwiceAcrossABodyClose(
            Certificate(id, CredentialScope.GLOBAL, "keystore-bytes".toByteArray()),
            MaterializationKind.Certificate,
        )
    }

    @Test
    fun `an archive wiped by the first body is on disk again for the second`() {
        val id = CredentialsId("bundle")
        materializeTwiceAcrossABodyClose(
            Zip(id, CredentialScope.GLOBAL, mapOf("a.txt" to "a".toByteArray())),
            MaterializationKind.Zip,
        ) { second ->
            assertEquals("a", String(Files.readAllBytes(second.resolve("a.txt"))))
        }
    }

    @Test
    fun `a body that has not wiped yet shares the path of the one before`() {
        val credential = SecretFile(CredentialsId("shared"), CredentialScope.GLOBAL, "x".toByteArray())
        withMaterializer { materializer ->
            val first = materializer.materialize(credential, MaterializationKind.SecretFile).path
            val second = materializer.materialize(credential, MaterializationKind.SecretFile).path
            assertEquals(first, second, "a live materialization was written twice")
        }
    }
}
