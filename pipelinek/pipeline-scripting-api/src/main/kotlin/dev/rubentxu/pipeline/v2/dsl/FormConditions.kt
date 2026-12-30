package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.OptionDependency
import dev.rubentxu.pipeline.v2.domain.ParameterCondition
import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import dev.rubentxu.pipeline.v2.domain.ParameterSpec

/**
 * The owner of the conditional rules a parameter declaration carries.
 *
 * [ParametersScope] collects the declarations and runs the blocks an author writes;
 * this object decides what those blocks mean: which declaration a condition attaches
 * to, whether a conditional default may stand beside the default already declared,
 * and which type each dependency of an option source carries. The caller performs
 * the effect — it evaluates the block and stores the result — so a second copy of
 * any of these decisions cannot grow beside this one.
 *
 * ## Why a written default refuses a conditional one
 *
 * A conditional default chooses the value by default while its condition holds, so a
 * declaration that already carries only one was never asked which branch it means.
 * Only [ParameterDefault.Absent] may be replaced: an empty text and `false` are
 * written defaults, and replacing either would silently discard what the author
 * wrote. Absence is the one case that declares no value, and therefore the one case
 * a condition may still choose.
 *
 * ## Why the order is the written order
 *
 * The conditions attach to the declaration they name and to nothing else, and the
 * dependencies of an option source are resolved when the declaration is whole:
 * each name keeps the place it was written in and takes the type the declaration
 * gives the parameter it names.
 */
internal object FormConditions {

    /**
     * The position of the parameter [name] in [specs], or the refusal that it is not
     * declared.
     *
     * @throws IllegalArgumentException when no declaration in [specs] carries [name]
     */
    fun indexOf(specs: List<ParameterSpec>, name: String): Int {
        val index = specs.indexOfFirst { it.name == name }
        require(index >= 0) {
            "the parameter '$name' is not declared by this pipeline"
        }
        return index
    }

    /**
     * The declaration [spec] with the condition that says when it is part of the run.
     *
     * The condition attaches to [spec] alone: its name, its place in the declaration
     * and every other declaration stay as they were.
     */
    fun withActiveIf(spec: ParameterSpec, condition: ParameterCondition): ParameterSpec =
        spec.copy(activeIf = condition)

    /**
     * The declaration [spec] with the condition that says when its obligation holds.
     *
     * The condition attaches to [spec] alone: an activity condition declared beside
     * it keeps its place, and the obligation the declaration itself states is not
     * rewritten.
     */
    fun withRequiredIf(spec: ParameterSpec, condition: ParameterCondition): ParameterSpec =
        spec.copy(requiredIf = condition)

    /**
     * The refusal that [spec] already declares the value by default a conditional one
     * would replace.
     *
     * Only absence may be replaced: a written text — the empty text included — and a
     * written boolean — `false` included — are values the author chose, and a
     * condition that replaced either would discard the choice without naming it.
     *
     * @throws IllegalArgumentException when [spec] declares a value by default
     */
    fun requireAbsentDefault(spec: ParameterSpec) {
        require(spec.defaultValue == ParameterDefault.Absent) {
            "the parameter '${spec.name}' already declares a default and cannot declare a conditional one"
        }
    }

    /**
     * The declaration [spec] with the conditional value by default [conditional].
     *
     * The caller has already refused a written default with [requireAbsentDefault],
     * before reading the block that built [conditional]: the refusal is the first
     * thing a declaration that cannot carry a conditional default meets.
     */
    fun withConditionalDefault(
        spec: ParameterSpec,
        conditional: ParameterDefault.Conditional,
    ): ParameterSpec = spec.copy(defaultValue = conditional)

    /**
     * The declaration [specs] with the dependencies of each option source resolved.
     *
     * A dependency is resolved HERE and not in the block that declares it: the type
     * of a dependency is the type the declaration gives that parameter, and the
     * declaration is whole only when the block ends. Each source keeps the order its
     * dependencies were written in, and a source nobody declared dependencies for
     * keeps the dependencies it already carried.
     *
     * @param optionDependencies the names each parameter's question depends on, by
     *   the name of the parameter whose question it is
     * @throws IllegalArgumentException when a dependency names a parameter the
     *   declaration does not declare
     */
    fun resolveDependencies(
        specs: List<ParameterSpec>,
        optionDependencies: Map<String, List<String>>,
    ): List<ParameterSpec> {
        if (optionDependencies.isEmpty()) return specs.toList()
        val declared = specs.associateBy { it.name }
        return specs.map { spec ->
            val names = optionDependencies[spec.name] ?: return@map spec
            val source = spec.options ?: return@map spec
            spec.copy(
                options = source.copy(
                    dependencies = names.map { name ->
                        val type = declared[name]?.type
                            ?: throw IllegalArgumentException(
                                "the options of the parameter '${spec.name}' depend on the " +
                                    "parameter '$name', which the declaration does not " +
                                    "declare",
                            )
                        OptionDependency(name, type)
                    },
                ),
            )
        }
    }

    /**
     * The names a question depends on, in the order they were written.
     *
     * The collector only holds names: the type of each dependency is the type the
     * declaration gives that parameter, resolved by [resolveDependencies] when the
     * declaration is whole.
     */
    internal class DependencyCollector {
        private val names = mutableListOf<String>()

        /** The question depends on the parameter [parameter]. */
        fun dependsOn(parameter: String) {
            names += parameter
        }

        /** The names the question depends on, in the order they were written. */
        fun build(): List<String> = names.toList()
    }
}

/**
 * Receiver scope for the dependencies of an option source.
 *
 * The scope collects the parameters the question depends on. The TYPE of each dependency is
 * not written here: it is the type the declaration gives that parameter, and a dependency
 * that named a type of its own would be a second spelling of the same fact.
 */
@ParametersDslMarker
class OptionDependenciesScope {
    private val dependencies = FormConditions.DependencyCollector()

    /**
     * The question depends on the parameter [parameter].
     *
     * @param parameter the name of the parameter, as the declaration spells it
     */
    fun dependsOn(parameter: String) {
        dependencies.dependsOn(parameter)
    }

    /** The names of the parameters the question depends on, in the order they were written. */
    fun build(): List<String> = dependencies.build()
}
