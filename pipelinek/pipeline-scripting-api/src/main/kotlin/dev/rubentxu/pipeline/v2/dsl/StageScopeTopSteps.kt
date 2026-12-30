package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.RuntimeConfig

/** Jenkins top-step builders kept separate from the core stage DSL. */
open class StageScopeTopSteps(
    stageName: String,
    runtimeConfig: RuntimeConfig,
) : StageScopeCore(stageName, runtimeConfig) {

    /**
     * The step-retrofit overload is REFUSED (a policy nobody reads is
     * metadata-without-an-interpreter): it projects a full
     * [dev.rubentxu.pipeline.v2.domain.durable.RetryPolicy] (maxAttempts +
     * baseMs + jitterMs) onto the preceding step, but NO runtime consumer reads
     * that policy — the canonical coordinator projects only `maxAttempts` from
     * the `core.retry` block-step payload, and baseMs/jitterMs are executed by
     * no code path. Declaring a delay that nothing honours is a silent lie.
     * The supported surface is the block form `retry(n) { ... }`, which lowers
     * to a `core.retry` Block Step and is honoured by the coordinator.
     *
     * This refusal is the RETIREMENT of the form, and it stays in the language
     * because a rejection that names the form that works is worth more than
     * the absence of the member: a script that wrote `retry(3, 5)` reads what
     * to write instead, instead of an overload error the compiler produces.
     * @throws IllegalArgumentException always.
*/
    @Suppress("UnusedParameter") // parameters retained so a rejected call fails
    // with THIS diagnostic instead of a bare Kotlin signature error.
    fun retry(count: Int, delaySeconds: Long? = null): Nothing = throw IllegalArgumentException(
        "retry(count = $count) at step level was removed: the projected retry policy had no " +
            "runtime consumer (the compiled path reads only the maxAttempts of the core.retry " +
            "block step; delaySeconds was never executed). Use the block form retry($count) { ... }.",
    )

    fun writeFile(file: String, text: String, encoding: String = "UTF-8") {
        sequence.declare(StepArguments.writeFile(file = file, text = text, encoding = encoding))
    }

    /**
     * Declares a step the plugin's own handler runs.
     *
     * The HISTORIC form: it names the version of the envelope the payload is
     * in, and it is the form every published script and every precompiled
     * plugin names. The value by default of the version lives HERE and not in
     * [StepEmitter]: the synthetic that carries it is a member of the class
     * that declares it, and moving it to the contract would move that
     * synthetic to the holder of the interface's defaults and would leave
     * every compiled consumer of this form without the method it calls.
     */
    fun registryStep(
        stepKey: dev.rubentxu.pipeline.v2.domain.PluginStepId,
        encodedInput: dev.rubentxu.pipeline.v2.domain.step.EncodedStepValue,
        schemaVersion: String = "dsl-v1",
    ) {
        sequence.declare(StepRegistryLookup.registryStep(stepKey, encodedInput, schemaVersion))
    }

    /**
     * The form the contract declares: the same step, without the version.
     *
     * The version of the envelope is the DSL's business, so a constructor of
     * steps states the STEP and the PAYLOAD and not the envelope. The two
     * forms declare the SAME step: this one delegates to the historic form,
     * and the step that comes out is the step that form declares.
     */
    fun registryStep(
        stepKey: dev.rubentxu.pipeline.v2.domain.PluginStepId,
        encodedInput: dev.rubentxu.pipeline.v2.domain.step.EncodedStepValue,
    ) {
        registryStep(stepKey, encodedInput, "dsl-v1")
    }

    /**
     * Declares a step that carries a body of steps.
     *
     * The HISTORIC form: it names the version of the envelope and it takes
     * the body in the scope of the stage. The value by default of the version
     * lives HERE for the reason the one of [registryStep] explains.
     */
    fun registryBlock(
        stepKey: dev.rubentxu.pipeline.v2.domain.PluginStepId,
        encodedInput: dev.rubentxu.pipeline.v2.domain.step.EncodedStepValue,
        schemaVersion: String = "dsl-v1",
        block: StepBodyScope.() -> Unit,
    ) {
        val inner = blockScope("registryBlock")
        inner.block()
        sequence.declare(StepRegistryLookup.registryBlock(stepKey, encodedInput, inner.steps(), schemaVersion))
    }

    /**
     * The form the contract declares: the same block, without the version.
     *
     * The body is written in the scope that hosts it, and that scope is the
     * stage: the body of a plugin's block is a body of steps of the stage
     * that carries it.
     */
    fun registryBlock(
        stepKey: dev.rubentxu.pipeline.v2.domain.PluginStepId,
        encodedInput: dev.rubentxu.pipeline.v2.domain.step.EncodedStepValue,
        block: StepBodyScope.() -> Unit,
    ) {
        registryBlock(stepKey, encodedInput, "dsl-v1", block)
    }

    /**
     * DECLARES the read of a file of the workspace.
     *
     * Jenkins hands the content of the file back to the script that wrote the
     * call. This call returns nothing: it declares the read, and the content
     * stays inside the typed output of the step, and the SCRIPTED form is the
     * one that decodes it back to a String. The evidence of the read —the path,
     * the digest and the size— arrives as the `FileRead` event, and the
     * content never enters the event channel.
     *
     * @param file the file, relative to the workspace of the stage
     * @param encoding the encoding the file is read with
     */
    fun readFile(file: String, encoding: String = "UTF-8") {
        sequence.declare(StepArguments.readFile(file = file, encoding = encoding))
    }

    /**
     * DECLARES the check of whether a file of the workspace exists.
     *
     * Jenkins hands the answer of the check back to the script that wrote the
     * call. This call returns nothing: it declares the check, and the answer
     * stays inside the typed output of the step, and the SCRIPTED form is the
     * one that decodes it back to a Boolean. The answer arrives as the
     * `FileExistsChecked` event, and a file that is not there is a legitimate
     * false and not a failure.
     *
     * @param file the file, relative to the workspace of the stage
     */
    fun fileExists(file: String) {
        sequence.declare(StepArguments.fileExists(file = file))
    }

    /**
     * A `withEnv` block: the steps it wraps run with the variables it declares.
     *
     * The block declares those variables for ITS OWN steps, and the runtime
     * applies them to them — `scope.parentEnv + envOverrides`, in the body
     * engine. A read inside the block that did not see them would bake the
     * value of the host into the plan while the child ran with the value of
     * the block, and the plan would say one thing about a variable the runtime
     * answers differently.
     *
     * The scope the block opens therefore reads with the overrides on top of
     * the variables the scope that opens the block declares: the declaration
     * wins, name by name, with the precedence the gate already uses. The
     * declaration does not travel back to the scope that opens the block: the
     * block declares the variables of its steps, and not the ones of its
     * parent.
     *
     * The name and the value are the ones the runtime reads, because the two
     * have to answer the same thing: the FIRST `=` separates them, and an
     * override without one declares the name with an empty value.
     *
     * What the runtime COMPOSES around those variables is not part of the
     * declaration: the child of the block runs with the environment the
     * model composes — the directories the toolchain adds to `PATH`, the
     * `PATH+=` prepends — and a read answers the value the block declares.
     *
     * @param overrides the variables the block declares, as `NAME=VALUE`.
     * @param block the steps that run with them.
     */
    fun withEnv(overrides: List<String>, block: StepBodyScope.() -> Unit) {
        val inner = blockScope("withEnv")
        inner.inheritedEnvironment = EnvironmentSpec(
            inner.inheritedEnvironment?.values.orEmpty() + declaredOverrides(overrides),
        )
        inner.block()
        sequence.declare(StepArguments.withEnv(overrides = overrides, steps = inner.steps()))
    }

    fun withEnv(overrides: Array<String>, block: StepBodyScope.() -> Unit) {
        withEnv(overrides.toList(), block)
    }

    fun withEnv(overrides: Map<String, String>, block: StepBodyScope.() -> Unit) {
        withEnv(overrides.map { "${it.key}=${it.value}" }, block)
    }

    /**
     * A `withTools` block: the steps it wraps run with the tools it declares
     * activated around them.
     *
     * The block declares requirements — a name and a version per tool — and
     * nothing else: no path travels into the plan, because where a release
     * is installed is a fact of the machine that runs the body, answered
     * when the body starts. A requirement no local installation satisfies
     * refuses the block by name before any step of it runs.
     *
     * A read inside the block does not see the activation: `env("JAVA_HOME")`
     * answers what the plan declares, and the tool's own variables reach
     * the children through their process environment, never through the
     * plan. The block therefore changes nothing in the scope it opens,
     * unlike `withEnv`, whose declaration the plan can read because the
     * author wrote the values.
     *
     * @param requirements the tools the block declares, by name and version.
     * @param block the steps that run with them activated.
     */
    fun withTools(
        requirements: List<dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement>,
        block: StepBodyScope.() -> Unit,
    ) {
        val inner = blockScope("withTools")
        inner.block()
        sequence.declare(StepArguments.withTools(requirements = requirements, steps = inner.steps()))
    }

    fun withTools(
        vararg requirements: dev.rubentxu.pipeline.v2.domain.tool.ToolRequirement,
        block: StepBodyScope.() -> Unit,
    ) {
        withTools(requirements.toList(), block)
    }

    /**
     * A `withEnvironment` block: the steps it wraps run with one reusable
     * environment activated around them.
     *
     * The block declares a reference — a name, and the revision and lock
     * that pin the definition it asks for — and nothing else. Which tools
     * it activates, which plain variables it publishes and which credential
     * references it binds are answered when the body starts, by resolving
     * the reference against the environments the machine publishes; a
     * reference whose pins no longer match refuses the block by name before
     * any step of it runs.
     *
     * A read inside the block does not see the activation, exactly as with
     * `withTools`: what the definition declares reaches the children through
     * their process environment when the body runs, never through the plan
     * the author read while compiling. Secrets are never among the answers
     * a read can give, because the block declares references and the lease
     * is taken when the body starts.
     *
     * @param reference the environment, by name and its pinned revision and lock.
     * @param block the steps that run with the environment activated.
     */
    fun withEnvironment(
        reference: dev.rubentxu.pipeline.v2.domain.environment.EnvironmentReference,
        block: StepBodyScope.() -> Unit,
    ) {
        val inner = blockScope("withEnvironment")
        inner.block()
        sequence.declare(StepArguments.withEnvironment(reference = reference, steps = inner.steps()))
    }

    /**
     * The name and the value each override declares.
     *
     * The rule is the one the runtime applies to the children of the block,
     * because the read and the environment have to answer the same thing: the
     * FIRST `=` separates the name from the value, and an override without one
     * declares the name with an empty value.
     *
     * @param overrides the overrides the block declares.
     * @return the variable each override declares, by name.
     */
    private fun declaredOverrides(overrides: List<String>): Map<String, String> =
        overrides.associate { override ->
            val separator = override.indexOf('=')
            if (separator < 0) {
                override to ""
            } else {
                override.substring(0, separator) to override.substring(separator + 1)
            }
        }

    fun archiveArtifacts(
        artifacts: String,
        allowEmptyArchive: Boolean = false,
        excludes: String = "",
        fingerprint: Boolean = false,
        name: String? = null,
    ) {
        sequence.declare(
            StepArguments.archiveArtifacts(
                artifacts = artifacts,
                allowEmptyArchive = allowEmptyArchive,
                excludes = excludes,
                fingerprint = fingerprint,
                artifactName = name,
            ),
        )
    }

    fun artifactQuery(name: String) {
        val encoded = "{\"kind\":\"artifactQuery\",\"name\":\"${escapeJsonString(name)}\"}"
        sequence.declare(
            StepSpec.RegistryStepSpec(
                stepKey = dev.rubentxu.pipeline.v2.domain.PluginStepId("core.artifact.query"),
                schemaVersion = "dsl-v1",
                encodedInput = dev.rubentxu.pipeline.v2.domain.step.EncodedStepValue(encoded),
            ),
        )
    }

    /**
     * Reads the EFFECTIVE value of a parameter the pipeline declares.
     *
     * The value is the one the run was started with: the one a caller delivered, or the
     * default the declaration itself carries when nobody delivered anything. A name the
     * pipeline does not declare is not a value anybody can read — the step fails by name
     * instead of answering one.
     *
     * This builder lowers to the registry Step `core.param`, which reads the run's
     * parameters through the run's own capability. The value is that step's runtime value
     * and NOTHING ELSE: it does not become a variable of the step's process and it does not
     * reach the shell. A pipeline that wants the value in a command asks for it there.
     *
     * The call returns nothing on purpose. A value returned here would be a text the author
     * could put in a command, and no text is knowable while the pipeline is being built —
     * the effective value depends on what the run is given, which is not known until the run
     * starts. Returning a placeholder would be a trap: the value that matters is the one the
     * step reads, and only the step reads it.
     *
     * @param name the name of the declared parameter the step reads
     */
    fun param(name: String) {
        require(name.isNotBlank()) {
            "a parameter read needs the name of the parameter it reads"
        }
        val encoded = "{\"kind\":\"param\",\"name\":\"${escapeJsonString(name)}\"}"
        sequence.declare(
            StepSpec.RegistryStepSpec(
                stepKey = dev.rubentxu.pipeline.v2.domain.PluginStepId("core.param"),
                schemaVersion = "dsl-v1",
                encodedInput = dev.rubentxu.pipeline.v2.domain.step.EncodedStepValue(encoded),
            ),
        )
    }

    fun dir(path: String, block: StepBodyScope.() -> Unit) {
        val inner = blockScope("dir")
        inner.block()
        sequence.dir(path, inner.steps())
    }

    /**
     * Holds a named resource for the duration of the nested block (/
     * Resource, timeout, reason, skipIfLocked).
     * Declarative construction only: this builder records a [StepSpec.Lock];
     * exclusion semantics, admission and events belong to the `core.lock`
     * handler behind the registry. `timeoutSeconds` is in seconds, the engine's
     * deadline unit (`timeoutUnit` of Jenkins is not exposed). `skipIfLocked`
     * with a `timeoutSeconds` is a contradictory declaration and is rejected as
     * typed input by the Step, not silently resolved here.
     * @param resource name of the resource to hold. Mandatory, as in Jenkins.
     * @param timeoutSeconds maximum wait once the resource is contended;
     *   `null` waits indefinitely.
     * @param reason human-readable motive surfaced in the lock events.
     * @param skipIfLocked when the resource is held, run nothing and succeed.
*/
    fun lock(
        resource: String,
        timeoutSeconds: Int? = null,
        reason: String? = null,
        skipIfLocked: Boolean = false,
        block: StepBodyScope.() -> Unit,
    ) {
        val inner = blockScope("lock")
        inner.block()
        sequence.lock(
            resource = resource,
            timeoutSeconds = timeoutSeconds,
            reason = reason,
            skipIfLocked = skipIfLocked,
            body = inner.steps(),
        )
    }

    /**
     * Asks a human and runs the body only if they say yes (/; Jenkins
     * `input`: message, ok, submitter, id).
     * Declarative construction only: this builder records a [StepSpec.Input]. Whether
     * the body runs, and what an abort means, belongs to the `core.input` handler
     * behind the registry — including the rejection of a blank `message` or `ok`,
     * which is a typed declaration error, not a silent pass-through.
     * @param message what to ask. Mandatory, and blank is rejected.
     * @param ok label of the affirmative answer, Jenkins `ok`.
     * @param submitter attribution of who is expected to answer. NOT an
     *   authorization boundary: this runner is headless and has no user database.
     * @param id correlation id for the request, Jenkins `id`.
     * @param timeoutSeconds bound on the wait; `null` waits until the enclosing
     *   block budget runs out.
*/
    fun input(
        message: String,
        ok: String = "Proceed",
        submitter: String? = null,
        id: String? = null,
        timeoutSeconds: Int? = null,
        block: StepBodyScope.() -> Unit,
    ) {
        val inner = blockScope("input")
        inner.block()
        sequence.declare(
            StepSpec.Input(
                message = message,
                ok = ok,
                submitter = submitter,
                id = id,
                timeoutSeconds = timeoutSeconds,
                steps = inner.steps(),
            ),
        )
    }

    protected fun escapeJsonString(s: String): String {
        val sb = StringBuilder(s.length + 2)
        for (c in s) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c.code < 0x20) sb.append("\\u").append("%04x".format(c.code)) else sb.append(c)
            }
        }
        return sb.toString()
    }
}
