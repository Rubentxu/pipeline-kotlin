package dev.rubentxu.pipeline.v2.application

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * The policy of `serve`, read from the files and flags the invocation names.
 *
 * ## The guarantee under trial
 *
 * The authorizations and the declaration the service may start are read as
 * one policy, before anything is composed: an authorization file that
 * cannot be read is refused before the record of the starts is read and
 * before any store is opened, and a record that cannot be read is refused
 * by its own name. An absence is not a refusal: a record that is not
 * there is an empty record.
 *
 * ## The capacity this serves
 *
 * The operator learns which material stopped the service, and a service
 * that starts over a policy nobody could read would serve a boundary
 * nobody chose.
 *
 * ## Why this instrument
 *
 * The cheapest instrument that can fail is the policy itself over a
 * temporary directory: no socket, no store and no process is started, and
 * the absence of the store and socket files is read afterwards. The
 * historical sample is a named authorization file with the flags of the
 * declaration; the limit samples are an invalid file, an unreadable
 * record, an empty standard input and a socket with no directory.
 */
class ServePolicyTest {

    @Test
    fun `a valid named file and the flags of the declaration are read as one policy`(@TempDir root: Path) {
        writeAuthorizations(root, "token-of-the-operator operator all\n")
        val invocation = invocationIn(
            root,
            "--scripts",
            root.resolve("scripts").toString(),
            "--workspaces",
            root.resolve("workspaces").toString(),
            "--run-deadline-ms",
            "1234",
            "--start-deadline-ms",
            "2345",
            "--max-supervised-runs",
            "7",
            "--run-allow-network",
        )

        val read = assertInstanceOf(ServePolicyReading.Read::class.java, ServePolicy.load(invocation, quietErr()))

        assertEquals(1, read.authorizations.size, "the authorization the operator named is read")
        assertEquals(listOf("operator"), read.authorizations.labels)
        assertEquals(
            root.resolve("scripts").toAbsolutePath().normalize(),
            read.declaration.scriptsRoot,
            "the directory of the scripts travels from the flags to the declaration",
        )
        assertEquals(
            root.resolve("workspaces").toAbsolutePath().normalize(),
            read.declaration.workspacesRoot,
            "the directory of the workspaces travels from the flags to the declaration",
        )
        assertEquals(1234L, read.declaration.deadlineMillis)
        assertEquals(2345L, read.declaration.startDeadlineMillis)
        assertEquals(7, read.declaration.maxSupervisedRuns)
        assertTrue(read.declaration.allowNetwork, "the network flag travels to the declaration")
        assertFalse(
            Files.exists(root.resolve("store.db")),
            "reading the policy opens no store",
        )
        assertFalse(
            Files.exists(root.resolve("service.sock")),
            "reading the policy opens no socket",
        )
    }

    @Test
    fun `the file the service owns is created when the operator named none`(@TempDir root: Path) {
        val invocation = invocationIn(root, namedAuthorizationFile = false)

        val read = assertInstanceOf(ServePolicyReading.Read::class.java, ServePolicy.load(invocation, quietErr()))

        assertEquals(1, read.authorizations.size, "the owned file holds the one authorization")
        assertTrue(
            Files.exists(root.resolve("authorizations")),
            "the file next to the socket is the one the service owns",
        )
        assertFalse(Files.exists(root.resolve("store.db")), "creating the owned file opens no store")
    }

    @Test
    fun `an invalid authorization file is refused before the record and before any store`(@TempDir root: Path) {
        writeAuthorizations(root, "only-one-field\n")
        Files.writeString(root.resolve(ServiceStartRegistry.FILE_NAME), "not a document")
        val invocation = invocationIn(root)

        val refused = assertInstanceOf(
            ServePolicyReading.Refused::class.java,
            ServePolicy.load(invocation, quietErr()),
        )
        val error = assertInstanceOf(CliError.ServiceUnavailable::class.java, refused.error)

        assertEquals(
            ServiceStartupRefusal.AuthorizationsRefused.reason,
            error.reason,
            "the authorization is read first, so its refusal is the one told",
        )
        assertFalse(Files.exists(root.resolve("store.db")), "a refused policy opens no store")
        assertFalse(Files.exists(root.resolve("service.sock")), "a refused policy opens no socket")
    }

    @Test
    fun `a record of the starts that cannot be read is refused by its own name`(@TempDir root: Path) {
        writeAuthorizations(root, "token-of-the-operator operator all\n")
        Files.writeString(root.resolve(ServiceStartRegistry.FILE_NAME), "not a document")
        val invocation = invocationIn(root)

        val refused = assertInstanceOf(
            ServePolicyReading.Refused::class.java,
            ServePolicy.load(invocation, quietErr()),
        )
        val error = assertInstanceOf(CliError.ServiceUnavailable::class.java, refused.error)

        assertEquals(
            ServiceStartupRefusal.StartsRecordRefused.reason,
            error.reason,
            "the record is a promise that cannot be kept unread",
        )
        assertFalse(Files.exists(root.resolve("store.db")), "a refused policy opens no store")
    }

    @Test
    fun `a private-auth service with no authorization on the standard input is refused by name`(
        @TempDir root: Path,
    ) {
        val invocation = invocationIn(root, "--trust-profile", "private-auth", namedAuthorizationFile = false)

        val refused = assertInstanceOf(
            ServePolicyReading.Refused::class.java,
            ServePolicy.load(invocation, quietErr(), ByteArrayInputStream(ByteArray(0))),
        )
        val error = assertInstanceOf(CliError.ServiceUnavailable::class.java, refused.error)

        assertEquals(
            ServiceStartupRefusal.NoAuthorizationOnStandardInput.reason,
            error.reason,
            "an empty standard input is an absence told apart from a file that cannot be read",
        )
        assertFalse(Files.exists(root.resolve("store.db")), "a refused policy opens no store")
    }

    @Test
    fun `a private-auth service reads its authorizations from the standard input`(@TempDir root: Path) {
        val invocation = invocationIn(root, "--trust-profile", "private-auth", namedAuthorizationFile = false)
        val input: InputStream = ByteArrayInputStream("token-of-the-operator operator all\n".toByteArray())

        val read = assertInstanceOf(
            ServePolicyReading.Read::class.java,
            ServePolicy.load(invocation, quietErr(), input),
        )

        assertEquals(1, read.authorizations.size, "the authorization on the standard input is read")
    }

    @Test
    fun `a socket with no directory is refused apart from an unreadable record`(@TempDir root: Path) {
        writeAuthorizations(root, "token-of-the-operator operator all\n")
        val invocation = invocationIn(root).copy(socketAbsolute = Path.of("/"))

        val refused = assertInstanceOf(
            ServePolicyReading.Refused::class.java,
            ServePolicy.load(invocation, quietErr()),
        )
        val error = assertInstanceOf(CliError.ServiceUnavailable::class.java, refused.error)

        assertEquals(
            ServiceStartupRefusal.SocketPathUnavailable.reason,
            error.reason,
            "the record is read next to the socket, so a socket with no directory cannot be served",
        )
        assertFalse(Files.exists(root.resolve("store.db")), "a refused policy opens no store")
    }

    /**
     * Writes the authorization file the operator named, readable by its owner alone.
     */
    private fun writeAuthorizations(root: Path, content: String) {
        val path = root.resolve("authorizations")
        Files.writeString(path, content)
        Files.setPosixFilePermissions(
            path,
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
        )
    }

    /**
     * The invocation the parser decides over [root], with [extra] words after the named material.
     */
    private fun invocationIn(
        root: Path,
        vararg extra: String,
        namedAuthorizationFile: Boolean = true,
    ): ServeInvocation {
        val named = listOf(
            "--db",
            root.resolve("store.db").toString(),
            "--control-root",
            root.resolve("control").toString(),
            "--socket",
            root.resolve("service.sock").toString(),
        ) + if (namedAuthorizationFile) {
            listOf("--authorization-file", root.resolve("authorizations").toString())
        } else {
            emptyList()
        }
        val parsed = CliServeParser.parse((named + extra.toList()).toTypedArray())
        return assertInstanceOf(ServeParseResult.Parsed::class.java, parsed).invocation
    }

    /**
     * A stream that tells nothing: a reading that degrades has its own rows elsewhere.
     */
    private fun quietErr(): PrintStream = PrintStream(ByteArrayOutputStream(), true, Charsets.UTF_8.name())
}
