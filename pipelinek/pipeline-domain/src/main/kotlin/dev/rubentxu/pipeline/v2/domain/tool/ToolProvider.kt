package dev.rubentxu.pipeline.v2.domain.tool

import java.io.File

/**
 * A handle over one acquired materialization, held for the length of a scope.
 *
 * Closing the handle ends the acquisition: the scope that acquired it is
 * over, and nothing it activated may be used again. Closing is idempotent
 * and must not fail the scope that ended: a release that threw would turn
 * a finished body into a failure it did not cause.
 */
interface ToolHandle : AutoCloseable {
    /** The materialization this handle acquired. */
    val materialization: ToolMaterialization

    override fun close()
}

/**
 * The outcome of acquiring one requirement from a provider.
 *
 * Acquisition is local and verified: a provider answers only with a release
 * it found installed and checked against the requirement, or with the named
 * reason it could not. There is no third answer in which a requirement is
 * honoured by approximation.
 */
sealed interface ToolAcquisition {

    /** The requirement was satisfied; the handle is held until its scope ends. */
    data class Acquired(val handle: ToolHandle) : ToolAcquisition

    /** The requirement could not be satisfied, for the reason named. */
    data class Refused(val reason: ToolRefusal) : ToolAcquisition
}

/**
 * The port that turns a tool requirement into a materialization already
 * installed on this machine.
 *
 * A provider performs no remote call and installs nothing: it resolves a
 * requirement against what is here, verifies the release it finds against
 * the requirement, and hands back a handle over it. What "installed" means
 * is the provider's own contract; the caller only ever sees requirements
 * go in and verified materializations — or named refusals — come out.
 */
fun interface ToolProvider {

    /**
     * Acquires [requirement] if a local installation satisfies it.
     *
     * On [ToolAcquisition.Acquired] the caller owns the handle and must
     * close it when the scope that acquired it ends, on every path out of
     * that scope. On [ToolAcquisition.Refused] nothing was acquired and
     * nothing needs closing.
     */
    fun acquire(requirement: ToolRequirement): ToolAcquisition
}

/**
 * Composes the environment overlay of one tool scope over its parent `PATH`.
 *
 * The composition is one rule, applied the same way at every nesting level:
 *
 * - `PATH` is structural: each tool's directories, in declaration order,
 *   come before the parent's entries, and duplicates keep their first
 *   occurrence. A nested scope therefore shadows the outer one by
 *   construction, and restoring the parent is simply not composing.
 * - Exports are lexical: a variable two tools of this scope export with
 *   different values refuses the composition, and a variable the parent
 *   already carries is overridden by this scope — the declaration nearest
 *   the body wins, as it does for a plain environment scope.
 * - `PATH` itself may not be exported by a tool: it is composed here, and
 *   a tool that wants directories on it declares them as such.
 *
 * The function is pure: it reads no environment and mutates nothing, so
 * siblings composed over the same parent cannot observe one another.
 *
 * @param parentPath the `PATH` the parent scope launches with, or `null`
 *   when the parent carries none.
 * @param materializations the tools this scope acquired, in declaration order.
 */
fun composeToolEnvironment(
    parentPath: String?,
    materializations: List<ToolMaterialization>,
): ToolComposition {
    val byTool = LinkedHashMap<String, ToolMaterialization>()
    for (materialization in materializations) {
        val previous = byTool[materialization.release.name]
        if (previous != null && previous.release != materialization.release) {
            return ToolComposition.Refused(ToolRefusal.DuplicateTool(materialization.release.name))
        }
        byTool[materialization.release.name] = materialization
    }
    val unique = byTool.values.toList()

    val exporterOf = LinkedHashMap<String, Pair<String, String>>()
    for (materialization in unique) {
        for ((variable, value) in materialization.exports) {
            if (variable == "PATH") {
                return ToolComposition.Refused(
                    ToolRefusal.ReservedExport(variable, materialization.release.name),
                )
            }
            val existing = exporterOf[variable]
            if (existing != null && existing.second != value) {
                return ToolComposition.Refused(
                    ToolRefusal.ConflictingExports(
                        variable,
                        existing.first,
                        materialization.release.name,
                    ),
                )
            }
            exporterOf[variable] = materialization.release.name to value
        }
    }

    val separator = File.pathSeparator
    val entries = mutableListOf<String>()
    for (materialization in unique) {
        for (directory in materialization.binDirectories) {
            if (directory.isNotBlank() && directory !in entries) entries.add(directory)
        }
    }
    for (entry in parentPath.orEmpty().split(separator)) {
        if (entry.isNotBlank() && entry !in entries) entries.add(entry)
    }

    val environment = LinkedHashMap<String, String>()
    environment["PATH"] = entries.joinToString(separator)
    for ((variable, exported) in exporterOf) {
        environment[variable] = exported.second
    }
    return ToolComposition.Composed(environment)
}
