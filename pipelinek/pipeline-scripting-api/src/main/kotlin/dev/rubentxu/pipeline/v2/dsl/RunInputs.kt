package dev.rubentxu.pipeline.v2.dsl

import dev.rubentxu.pipeline.v2.domain.ClientInputRules
import dev.rubentxu.pipeline.v2.domain.ParameterDefault
import dev.rubentxu.pipeline.v2.domain.ParameterOptionSource
import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.domain.option.ResolvedOptions
import dev.rubentxu.pipeline.v2.domain.option.ResolvedParameterOptions

/**
 * The parameters a run was started with, checked against the declaration of the pipeline.
 *
 * ## What this is
 *
 * A set of NAME/VALUE pairs that the pipeline DECLARED it accepts, together with the
 * declaration they were checked against. It is a snapshot: it is read once, when the run
 * starts, and it does not change while the run lives.
 *
 * ## What this is NOT
 *
 * It is not the environment of the run: a parameter is an input of the run, and the
 * environment is a different channel with a different reach (see the configuration, which IS
 * the environment). It is not a secret, and nothing here can tell a secret from a plain text:
 * a secret IS a text, and there is no oracle.
 *
 * ## Why the rules live HERE and not in the caller
 *
 * Because there are three callers and they must not disagree: the command line, which
 * validates the values the operator typed against the declaration it compiled; the service,
 * which validates the values a client delivered against the contract the client knows; and
 * the child, which validates the same values against the declaration of the SCRIPT, which is
 * the truth. One type, one set of rules, one answer.
 *
 * ## Why the declaration is checked too
 *
 * Because the declaration is DATA when it travels: a contract that crossed a socket is
 * whatever the client sent. A declaration the product cannot interpret —a type it does not
 * know, a name declared twice, a closed set with nothing in it— cannot be checked against,
 * so the request that carries it is refused instead of being read as if it were sound.
 */
class RunInputs private constructor(
    /**
     * The declaration the values were checked against.
     *
     * The declaration is kept whole, and not only the values: a consumer that asks what the
     * run accepted has to be able to see what it was accepted AGAINST.
     */
    val declaration: List<ParameterSpec>,
    /**
     * The accepted values, by name.
     *
     * The map holds the EFFECTIVE values: the ones that were delivered plus the defaults of
     * the optional parameters that were omitted. A required parameter is always present,
     * because the caller had to deliver it, and an optional parameter that declares no
     * default and was not delivered is ABSENT from the map. Absence and the empty text are
     * therefore two states of the map: a name that is missing was not provisioned, and a
     * name whose value is `""` was provisioned with the empty text.
     */
    val values: Map<String, String>,
) {

    /** Whether these inputs carry nothing. */
    val isEmpty: Boolean get() = values.isEmpty()

    /** How many values these inputs carry. */
    val size: Int get() = values.size

    /**
     * The shape of these inputs, without their values.
     *
     * The values do not travel: they are the caller's own text, and a log line that carried
     * them would publish them to whoever reads the log.
     */
    override fun toString(): String = "RunInputs(${values.size} values)"

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is RunInputs && other.declaration == declaration && other.values == values
            )

    override fun hashCode(): Int = 31 * declaration.hashCode() + values.hashCode()

    /**
     * The rules, the vocabulary of the types and the texts the product owns.
     *
     * They live in the companion because they are the SAME rules for the three
     * callers, and a rule that had two homes would have two answers: the
     * command line, the service and the child all ask this one.
     */
    companion object {

        /** The type of a parameter that accepts any text. */
        const val TYPE_STRING: String = "string"

        /** The type of a parameter that accepts `true` or `false`. */
        const val TYPE_BOOLEAN: String = "boolean"

        /** The type of a parameter that accepts one of a closed set of texts. */
        const val TYPE_CHOICE: String = "choice"

        /**
         * The type of a parameter whose accepted set is decided by an authorized provider.
         *
         * The word names the SET and not the shape of the declaration: the shape of a
         * declaration never depends on the values of a run. The texts this parameter accepts
         * are the ones the provider named in its declaration offers, and the run is refused
         * when the value it carries is not among them.
         */
        const val TYPE_DYNAMIC: String = "dynamic"

        /** The inputs that carry nothing: no declaration and no values. */
        val EMPTY: RunInputs = RunInputs(emptyList(), emptyMap())

        /**
         * The shape of the name of a parameter.
         *
         * The rule is the PRODUCT's, and it lives in the domain with the other channel that
         * obeys it —the configuration of a run— so that the two checkers cannot disagree
         * about what a name may look like. A rule that has two homes has two answers, and
         * the second one is the one nobody read.
         *
         * It is READ by the description of the declaration, so that the description and the
         * checker cannot disagree about what a name may look like.
         */
        val NAME_PATTERN: Regex = ClientInputRules.NAME_PATTERN

        /**
         * The prefixes the product owns.
         *
         * They are the PRODUCT's, and they live in the domain with the other channel that
         * obeys them, for the same reason the shape of a name does: a prefix list written
         * twice is a list that drifts.
         *
         * They are READ by the description of the declaration, for the same reason the shape
         * of a name is.
         */
        val RESERVED_PREFIXES: List<String> = ClientInputRules.RESERVED_PREFIXES

        /**
         * The inputs of [declaration] and [raw], or the refusal that there are none.
         *
         * The checks are pure and they have no effect: the inputs are either accepted whole
         * or refused whole, and nothing is written anywhere by the answer.
         *
         * ## The order of the checks is the contract
         *
         * The order is fixed so that a given set of inputs always produces the same reason,
         * and so that the reasons are ordered from the most general to the most specific:
         *
         *  1. whether the DECLARATION is one this product can check against;
         *  2. whether the name of every delivered value has the shape of a name and does not
         *     belong to the product;
         *  3. whether every delivered value names a parameter the declaration declares;
         *  4. whether every parameter the declaration requires was delivered;
         *  5. whether every effective value fits the type of its parameter;
         *  6. whether every effective value satisfies the constraints its parameter declares.
         */
        fun of(declaration: List<ParameterSpec>, raw: Map<String, String>): RunInputsOutcome =
            of(declaration, raw, ResolvedOptions.EMPTY)

        /**
         * The inputs of [declaration] and [raw], checked against the options [options] that
         * are in effect.
         *
         * The [options] are the ones a provider answered for the values this run carries, and
         * they are what a parameter that takes its texts from a provider is checked against.
         * A parameter that declares a provider and has no options in effect is REFUSED: a
         * run whose values are not checked against the set that is in effect is a run whose
         * set nobody knows.
         *
         * The checks are the ones [of] applies, in the same order, and the options are the
         * LAST thing that is checked: a value that does not fit its type is refused before
         * anybody asks a provider whether the value is one of the options it offers.
         */
        fun of(
            declaration: List<ParameterSpec>,
            raw: Map<String, String>,
            options: ResolvedOptions,
        ): RunInputsOutcome {
            declarationRefusal(declaration)?.let { return RunInputsOutcome.Refused(it) }

            for (name in raw.keys) {
                if (!NAME_PATTERN.matches(name)) {
                    return RunInputsOutcome.Refused(RunInputsRefusal.TheNameIsNotLegal(name))
                }
                if (isReserved(name)) {
                    return RunInputsOutcome.Refused(RunInputsRefusal.TheNameIsReserved(name))
                }
            }

            val declared = LinkedHashMap<String, ParameterSpec>()
            for (spec in declaration) {
                declared[spec.name] = spec
            }

            for (name in raw.keys) {
                if (!declared.containsKey(name)) {
                    return RunInputsOutcome.Refused(RunInputsRefusal.TheParameterIsUnknown(name))
                }
            }

            // The conditions of the declaration are resolved over the values the caller
            // delivered, and the resolution decides which parameters are part of THIS run:
            // an inactive parameter carries no value, is not exported and carries no
            // obligation.
            val resolution = ConditionalResolution.resolve(declaration, raw)

            for (spec in declaration) {
                if (!raw.containsKey(spec.name)) continue
                if (resolution.stateOf(spec.name) == ParameterState.Inactive) {
                    return RunInputsOutcome.Refused(RunInputsRefusal.TheParameterIsInactive(spec.name))
                }
            }

            for (spec in declaration) {
                if (spec.name !in resolution.required) continue
                if (!raw.containsKey(spec.name)) {
                    return RunInputsOutcome.Refused(RunInputsRefusal.TheParameterIsMissing(spec.name))
                }
            }

            val effective = LinkedHashMap<String, String>()
            for (spec in declaration) {
                val value = resolution.values[spec.name] ?: continue
                effective[spec.name] = value
                if (!valueFits(spec, value)) {
                    return RunInputsOutcome.Refused(
                        RunInputsRefusal.TheValueHasTheWrongType(spec.name, spec.type),
                    )
                }
                ParameterConstraintCheck.violation(spec, value)?.let { violation ->
                    return RunInputsOutcome.Refused(
                        RunInputsRefusal.TheValueBreaksAConstraint(
                            spec.name,
                            violation.constraint,
                            violation.expected,
                        ),
                    )
                }
            }

            optionRefusal(declaration, effective, options)?.let {
                return RunInputsOutcome.Refused(it)
            }

            return RunInputsOutcome.Accepted(RunInputs(declaration.toList(), effective))
        }

        /**
         * The refusal of a value that the options in effect do not answer, or null when they
         * do.
         *
         * A parameter that takes its texts from a provider is checked against the options
         * that are in effect for it, and the options are checked against the values of the
         * run they were resolved for: an answer that was given for other values is an answer
         * this run cannot use.
         *
         * The value itself is never echoed: the refusal names the parameter and the rule, and
         * the operator has to read the options to know what the parameter accepts.
         */
        private fun optionRefusal(
            declaration: List<ParameterSpec>,
            effective: Map<String, String>,
            options: ResolvedOptions,
        ): RunInputsRefusal? {
            for (spec in declaration) {
                val source = spec.options ?: continue
                val value = effective[spec.name] ?: continue
                val resolved = options.of(spec.name)
                    ?: return RunInputsRefusal.TheOptionsWereNotResolved(
                        spec.name,
                        "no options in effect answer this declaration",
                    )
                if (resolved.providerId != source.providerId) {
                    return RunInputsRefusal.TheOptionsWereNotResolved(
                        spec.name,
                        "the options in effect were resolved by the provider " +
                            "'${resolved.providerId}'",
                    )
                }
                val why = dependencyMismatch(source, resolved, effective)
                if (why != null) {
                    return RunInputsRefusal.TheOptionsWereNotResolved(spec.name, why)
                }
                if (value !in resolved.values) {
                    return RunInputsRefusal.TheOptionIsStale(spec.name)
                }
            }
            return null
        }

        /**
         * The reason the options in effect do not answer this run, or null when they do.
         *
         * The options were resolved for the values the run carries, and the run carries the
         * EFFECTIVE values: the value a caller delivered or the one the declaration carries
         * by default. A dependency whose value is not the one the options were resolved for
         * means the options answer another run.
         */
        private fun dependencyMismatch(
            source: ParameterOptionSource,
            resolved: ResolvedParameterOptions,
            effective: Map<String, String>,
        ): String? {
            for (dependency in source.dependencies) {
                val asked = resolved.dependencies
                    .firstOrNull { it.parameter == dependency.parameter }
                    ?: return "the options in effect were resolved without the dependency " +
                        "'${dependency.parameter}'"
                if (asked.type != dependency.type) {
                    return "the options in effect were resolved with the dependency " +
                        "'${dependency.parameter}' read as a '${asked.type}'"
                }
                if (asked.value != effective[dependency.parameter]) {
                    return "the options in effect were resolved for another value of the " +
                        "dependency '${dependency.parameter}'"
                }
            }
            return null
        }

        /**
         * The EFFECTIVE values of [declaration] for the values [raw] carries, by name.
         *
         * The effective values are the ones the run will carry: the value a caller delivered
         * or the value the declaration carries by default, and the value of a parameter whose
         * condition does not hold is not among them.
         *
         * They are published because the options of a parameter are resolved for them: a
         * provider is asked with the values the run carries and not with the ones a caller
         * happened to type, and a resolution made with the wrong values answers a run that
         * is not this one.
         */
        fun effectiveValues(
            declaration: List<ParameterSpec>,
            raw: Map<String, String>,
        ): Map<String, String> = ConditionalResolution.resolve(declaration, raw).values

        /**
         * The typed value of the parameter [name] while the plan is built.
         *
         * It answers the same EFFECTIVE value [of] puts in the map of the run — the delivered
         * value when there is one, the declaration's default otherwise, and ABSENT when there is
         * neither — and it answers it as the CASE the declaration's type names. A text on a
         * boolean declaration, or a text outside a closed set, never becomes a value: the read
         * is refused instead, naming the parameter and the type it declares, and without
         * repeating the delivered text.
         *
         * What it does NOT do is decide the admission of the run. A name the declaration does
         * not declare is refused here because there is no value to answer; an unknown DELIVERED
         * name that is never read is not refused here, and a required parameter that nobody
         * delivered answers [ParameterValue.Absent] instead of a new refusal. Those two rules
         * belong to [of], which the run applies once the declaration is complete.
         *
         * The declaration is the one collected SO FAR: the script is still being evaluated, so a
         * parameter declared after the read is not declared while the read happens.
         *
         * @throws IllegalArgumentException when [name] is not declared, when the effective value
         *   does not fit the declared type, or when the declaration names a type this product
         *   does not know
         */
        internal fun effectiveValue(
            declaration: List<ParameterSpec>,
            delivered: Map<String, String>,
            name: String,
        ): ParameterValue {
            val spec = declaration.lastOrNull { it.name == name }
                ?: throw IllegalArgumentException(
                    "the parameter '$name' is not declared by the pipeline",
                )
            val resolution = ConditionalResolution.resolve(declaration, delivered)
            return when (val state = resolution.stateOf(name)) {
                is ParameterState.Inactive -> ParameterValue.Inactive
                is ParameterState.Absent -> ParameterValue.Absent
                is ParameterState.Value -> {
                    if (delivered.containsKey(name)) return typed(spec, state.text)
                    if (!defaultFits(spec, spec.defaultValue)) throw defaultDoesNotFit(spec)
                    typed(spec, state.text)
                }
            }
        }

        /**
         * The typed value of the text [text] under [spec], or the refusal that it does not fit.
         *
         * The fit is decided by [valueFits], the same rule [of] applies to the effective values
         * of a run, so a read cannot accept a value the admission of the run would refuse.
         */
        private fun typed(spec: ParameterSpec, text: String): ParameterValue = when (spec.type) {
            TYPE_STRING -> ParameterValue.Text(text)
            TYPE_BOOLEAN -> {
                if (!valueFits(spec, text)) throw valueDoesNotFit(spec)
                ParameterValue.Flag(text == "true")
            }

            TYPE_CHOICE -> {
                if (!valueFits(spec, text)) throw valueDoesNotFit(spec)
                ParameterValue.Choice(text)
            }

            TYPE_DYNAMIC -> {
                if (!valueFits(spec, text)) throw valueDoesNotFit(spec)
                ParameterValue.Choice(text)
            }

            else -> throw IllegalArgumentException(
                "the parameter '${spec.name}' declares the type '${spec.type}', which this " +
                    "product does not know",
            )
        }

        /** The refusal of an effective value that does not fit the declaration of [spec]. */
        private fun valueDoesNotFit(spec: ParameterSpec): IllegalArgumentException =
            IllegalArgumentException(
                "the value of the parameter '${spec.name}' does not fit the type '${spec.type}'",
            )

        /** The refusal of a default that does not fit the declaration of [spec]. */
        private fun defaultDoesNotFit(spec: ParameterSpec): IllegalArgumentException =
            IllegalArgumentException(
                "the default of the parameter '${spec.name}' does not fit the type '${spec.type}'",
            )

        /**
         * The refusal of a declaration this product cannot check against, or nothing.
         *
         * A declaration is refused when it says a type the product does not know, when it
         * declares a name twice, when it declares a name that is not the product's to give,
         * when a closed set carries nothing, when a type that is not closed carries a set,
         * when a declared constraint is illegal for the type or contradicts another constraint,
         * when a default does not fit the type it is declared with, or when a default breaks a
         * constraint the declaration states.
         *
         * ## Why the default is checked HERE and not with the values
         *
         * Because a default that does not fit its own type is a defect of the AUTHOR and not
         * of the caller: the caller cannot fix it, and a refusal that named the caller would
         * send it to fix something it never wrote. The default is part of the declaration, and
         * the declaration is checked first.
         *
         * ## Why it can be asked on its own
         *
         * Because a declaration can be judged before any value exists: the service judges the
         * declaration of an approved manifest before it describes it, and a description of a
         * declaration [of] would refuse is a form whose every submission is refused. Asking
         * [of] with no values would not answer that question, because a declaration with a
         * required parameter is refused for the missing value and not for itself.
         */
        fun declarationRefusal(declaration: List<ParameterSpec>): RunInputsRefusal? {
            val seen = HashSet<String>()
            for (spec in declaration) {
                if (!NAME_PATTERN.matches(spec.name)) {
                    return RunInputsRefusal.TheNameIsNotLegal(spec.name)
                }
                if (isReserved(spec.name)) {
                    return RunInputsRefusal.TheNameIsReserved(spec.name)
                }
                if (!seen.add(spec.name)) {
                    return RunInputsRefusal.TheDeclarationIsNotLegal(
                        "the parameter '${spec.name}' is declared more than once",
                    )
                }
                when (spec.type) {
                    TYPE_STRING, TYPE_BOOLEAN -> {
                        if (spec.choices.isNotEmpty()) {
                            return RunInputsRefusal.TheDeclarationIsNotLegal(
                                "the parameter '${spec.name}' is of the type '${spec.type}' and " +
                                    "may not carry a set of choices",
                            )
                        }
                    }

                    TYPE_CHOICE -> {
                        if (spec.choices.isEmpty()) {
                            return RunInputsRefusal.TheDeclarationIsNotLegal(
                                "the parameter '${spec.name}' is of the type '$TYPE_CHOICE' and " +
                                    "has to declare the texts it accepts",
                            )
                        }
                    }

                    TYPE_DYNAMIC -> {
                        if (spec.options == null) {
                            return RunInputsRefusal.TheDeclarationIsNotLegal(
                                "the parameter '${spec.name}' is of the type '$TYPE_DYNAMIC' and " +
                                    "has to declare the provider its options come from",
                            )
                        }
                    }

                    else -> {
                        return RunInputsRefusal.TheDeclarationIsNotLegal(
                            "the parameter '${spec.name}' declares the type '${spec.type}', which " +
                                "this product does not know",
                        )
                    }
                }
                if (spec.options != null && spec.type != TYPE_DYNAMIC) {
                    return RunInputsRefusal.TheDeclarationIsNotLegal(
                        "the parameter '${spec.name}' declares the provider its options come " +
                            "from and is of the type '${spec.type}', which takes its texts " +
                            "from its own declaration",
                    )
                }
                ParameterConstraintDeclaration.refusal(spec)?.let { return it }
                val default = spec.defaultValue
                if (default != ParameterDefault.Absent) {
                    defaultRefusal(spec, default)?.let { return it }
                }
            }
            optionSourceRefusal(declaration)?.let { return it }
            return ConditionalParameters.refusal(declaration)
        }

        /**
         * The refusal of a declaration whose option sources do not answer the declaration,
         * or null when they do.
         *
         * A source depends on other parameters of the same declaration, and a dependency
         * that names a parameter nobody declared is a question nobody can answer. A
         * dependency that expects a type the parameter does not declare is a question whose
         * operands have another shape than the one the provider would be asked with.
         */
        private fun optionSourceRefusal(declaration: List<ParameterSpec>): RunInputsRefusal? {
            val declared = declaration.associateBy { it.name }
            for (spec in declaration) {
                val source = spec.options ?: continue
                for (dependency in source.dependencies) {
                    if (dependency.parameter == spec.name) {
                        return RunInputsRefusal.TheDeclarationIsNotLegal(
                            "the options of the parameter '${spec.name}' depend on the " +
                                "parameter '${dependency.parameter}', which is the parameter " +
                                "itself",
                        )
                    }
                    val other = declared[dependency.parameter]
                        ?: return RunInputsRefusal.TheDeclarationIsNotLegal(
                            "the options of the parameter '${spec.name}' depend on the " +
                                "parameter '${dependency.parameter}', which the declaration " +
                                "does not declare",
                        )
                    if (other.type != dependency.type) {
                        return RunInputsRefusal.TheDeclarationIsNotLegal(
                            "the options of the parameter '${spec.name}' depend on the " +
                                "parameter '${dependency.parameter}' as a " +
                                "'${dependency.type}', and it is declared as a " +
                                "'${other.type}'",
                        )
                    }
                }
            }
            return null
        }

        /**
         * The refusal of a default that does not fit its own declaration, or null when it
         * does.
         *
         * A conditional default is judged BRANCH by branch: the default it chooses is the
         * default of the parameter, so a branch that does not fit the declared type or that
         * breaks a declared constraint is a defect of the author, exactly as a static default
         * that does not fit is.
         */
        private fun defaultRefusal(
            spec: ParameterSpec,
            default: ParameterDefault,
        ): RunInputsRefusal? {
            if (default is ParameterDefault.Conditional) {
                for (branch in listOf(default.whenTrue, default.whenFalse)) {
                    if (branch == ParameterDefault.Absent) continue
                    if (!defaultFits(spec, branch)) {
                        return RunInputsRefusal.TheDeclarationIsNotLegal(
                            "the parameter '${spec.name}' declares a conditional default whose " +
                                "branch does not fit the type '${spec.type}'",
                        )
                    }
                    val branchText = branch.textOrNull() ?: continue
                    ParameterConstraintCheck.violation(spec, branchText)?.let { violation ->
                        return RunInputsRefusal.TheDefaultBreaksAConstraint(
                            spec.name,
                            violation.constraint,
                            violation.expected,
                        )
                    }
                }
                return null
            }
            if (!defaultFits(spec, default)) {
                return RunInputsRefusal.TheDeclarationIsNotLegal(
                    "the parameter '${spec.name}' declares the default '${default.textOrNull()}', " +
                        "which does not fit the type '${spec.type}'",
                )
            }
            val defaultText = default.textOrNull()
            if (defaultText != null) {
                ParameterConstraintCheck.violation(spec, defaultText)?.let { violation ->
                    return RunInputsRefusal.TheDefaultBreaksAConstraint(
                        spec.name,
                        violation.constraint,
                        violation.expected,
                    )
                }
            }
            return null
        }

        /**
         * Whether [value] fits the type of [spec].
         *
         * A text fits a text. A text fits a boolean when it is `true` or `false`, and the
         * spelling is EXACT: a value that said `True` would be a text the caller can read but
         * the type cannot hold, and the run would have to guess which one the caller meant.
         * A text fits a closed set when it is one of the texts of the set. A text fits a
         * parameter whose set is decided by a provider, and whether it is one of the offered
         * texts is checked against the options in effect.
         */
        private fun valueFits(spec: ParameterSpec, value: String): Boolean =
            when (spec.type) {
                TYPE_STRING -> true
                TYPE_BOOLEAN -> value == "true" || value == "false"
                TYPE_CHOICE -> value in spec.choices
                TYPE_DYNAMIC -> true
                else -> false
            }

        /**
         * Whether [default] fits the type of [spec].
         *
         * The default is TYPED, and the type of the declaration is what says which state fits:
         * a boolean default is a [ParameterDefault.Flag] and never the text of a boolean, and a
         * text default is a [ParameterDefault.Text] and never a flag. The state is not read
         * from the text a default carries, so a declaration that spells the text "true" on a
         * boolean parameter is refused instead of being reinterpreted as the boolean it names.
         */
        private fun defaultFits(spec: ParameterSpec, default: ParameterDefault): Boolean =
            when (default) {
                is ParameterDefault.Absent -> false
                is ParameterDefault.Conditional ->
                    defaultFits(spec, default.whenTrue) && defaultFits(spec, default.whenFalse)

                is ParameterDefault.Text -> when (spec.type) {
                    TYPE_STRING -> true
                    TYPE_CHOICE -> default.value in spec.choices
                    TYPE_DYNAMIC -> true
                    else -> false
                }

                is ParameterDefault.Flag -> spec.type == TYPE_BOOLEAN
            }

        /**
         * Whether [name] begins with one of the product's own prefixes.
         *
         * A loop and not `any { }`: the rule is about EVERY prefix, and `any { }` is a
         * function the compiler inlines into the caller, so the branch it introduces is not a
         * line of this file.
         */
        private fun isReserved(name: String): Boolean {
            for (prefix in RESERVED_PREFIXES) {
                if (name.startsWith(prefix)) return true
            }
            return false
        }

        /**
         * The canonical text of a [declaration] and the [values] delivered against it, the one
         * that reaches a fingerprint.
         *
         * ## What the fingerprint is of
         *
         * Of the REQUEST: the declaration the client carries and the values it delivered. It
         * is NOT of the effective values, because those are derived: two requests that carry
         * the same declaration and the same delivered values are the same request, whatever
         * the defaults of the declaration are.
         *
         * ## Why the encoding is not a plain join
         *
         * Because a plain join is not injective, and a fingerprint that collides is a
         * fingerprint that says two different requests are the same request. `{"A":"1","B":"2"}`
         * and `{"A":"1\nB=2"}` joined as `name=value` are the same text, and so would be the
         * same fingerprint: the second request would be answered with the run of the first.
         *
         * ## What the encoding is
         *
         * The declared parameters sorted by name, and every field LENGTH-PREFIXED —the length
         * of the name, then the name, then the length of the type, then the type, then the
         * length of the set of choices, then the set, then the length of the default, then the
         * default, then the length of the value, then the value— joined with `|`. With the
         * lengths in front, the text says exactly where each field ends, so no value can
         * imitate a separator.
         *
         * ## Why the type, the set and the default travel with the value
         *
         * Because the value alone does not say what was asked for: the text `true` is a
         * boolean for one declaration and a text for another, and two requests that carry
         * the same text under different declarations are not the same request.
         *
         * The empty declaration and the empty values produce the EMPTY text, and a
         * fingerprint that has nothing to say about the parameters says nothing.
         */
        fun canonicalText(declaration: List<ParameterSpec>, values: Map<String, String>): String =
            declaration
                .sortedBy { it.name }
                .joinToString("|") { spec ->
                    val value = values[spec.name]
                    val choices = spec.choices.joinToString(",")
                    val default = spec.defaultValue.textOrNull().orEmpty()
                    val base = spec.name.length.toString() + ":" + spec.name + "=" +
                        spec.type.length.toString() + ":" + spec.type + "=" +
                        choices.length.toString() + ":" + choices + "=" +
                        default.length.toString() + ":" + default + "=" +
                        (value?.length ?: -1).toString() + ":" + value.orEmpty()
                    val extensions = extensionsOf(spec)
                    if (extensions.isEmpty()) base else base + "!" + extensions
                }

        /**
         * The extension a declaration appends to its canonical text, or the empty text when
         * the declaration states nothing the first encoding could not write.
         *
         * ## Why the extension exists
         *
         * Because the first encoding wrote neither the obligation nor the description of a
         * declaration. Those facts are appended only when they say something the first
         * encoding could not, so a request named by the first encoding keeps the text — and
         * therefore the fingerprint — it had.
         *
         * ## Why the empty text carries no mark
         *
         * Because the first encoding wrote the empty default and the absent one with the same
         * bytes, and a mark for the empty text would rename every request already recorded
         * against a declaration with an empty default: a repetition of it after an upgrade
         * would be answered as a conflict instead of with the run it named. The fingerprint is
         * of the REQUEST and keeps the conflation the first encoding had; the identity of the
         * DECLARATION — the digest the wire names a contract with — is what tells the empty
         * text from the absence.
         *
         * ## What each mark is
         *
         * `r` and `o` say the parameter is required or optional when that differs from the
         * rule the first encoding derived (no default required the value); `d` is the length
         * of the description and the description itself; `c` is the length of the canonical
         * text of the constraints and that text. Each mark is length-delimited, so a value
         * cannot imitate another mark, and a declaration that carries none of them keeps the
         * canonical text the first encoding wrote.
         */
        private fun extensionsOf(spec: ParameterSpec): String = buildString {
            val derived = spec.defaultValue == ParameterDefault.Absent
            if (spec.required != derived) append(if (spec.required) 'r' else 'o')
            spec.description?.let { description ->
                append('d').append(description.length.toString()).append(':').append(description)
            }
            if (!spec.constraints.isEmpty) {
                val constraints = spec.constraints.canonicalText()
                append('c').append(constraints.length.toString()).append(':').append(constraints)
            }
            val conditional = spec.defaultValue as? ParameterDefault.Conditional
            if (conditional != null) {
                val text = conditional.canonicalText()
                append('w').append(text.length.toString()).append(':').append(text)
            }
            spec.activeIf?.let { condition ->
                val text = condition.canonicalText()
                append('i').append(text.length.toString()).append(':').append(text)
            }
            spec.requiredIf?.let { condition ->
                val text = condition.canonicalText()
                append('q').append(text.length.toString()).append(':').append(text)
            }
        }
    }
}

/**
 * What the parameters of a request turned out to be.
 *
 * Two shapes, and a caller has to act on both: the parameters are accepted, or they are
 * refused with a name.
 */
sealed interface RunInputsOutcome {

    /** The parameters broke no rule. */
    data class Accepted(val inputs: RunInputs) : RunInputsOutcome

    /** The parameters broke a rule, and the refusal says which one. */
    data class Refused(val refusal: RunInputsRefusal) : RunInputsOutcome
}

/**
 * The rules a set of parameters may break.
 *
 * ## Why the reasons are WORDS and not exceptions
 *
 * Because the refusal travels: it is what the service tells the client, and a client that
 * receives an exception has to read a stack trace to learn what to fix. Each word says which
 * rule was broken, and the detail says which one in prose.
 *
 * ## Why each refusal NAMES the parameter
 *
 * Because a pipeline declares several parameters and the caller has to know which one to
 * fix. A reason that says "a parameter is wrong" without saying which leaves the caller
 * comparing the declaration with the values by hand, one pair at a time.
 */
sealed interface RunInputsRefusal {

    /** The word that names the rule that was broken. */
    val reason: String

    /** The sentence that says which rule it was, in prose. */
    val detail: String

    /**
     * The declaration cannot be checked against.
     *
     * The declaration travelled as data and the product cannot read it: a type it does not
     * know, a name declared twice, a closed set with nothing in it. The [why] says which of
     * those it is.
     */
    data class TheDeclarationIsNotLegal(val why: String) : RunInputsRefusal {
        override val reason: String = "the-declaration-is-not-legal"
        override val detail: String = why
    }

    /**
     * A name does not have the shape of a name.
     *
     * The rule is the product's, and it is the same one the configuration obeys: the alphabet
     * of a shell variable, closed, with no `+`.
     */
    data class TheNameIsNotLegal(val parameter: String) : RunInputsRefusal {
        override val reason: String = "the-parameter-name-is-not-legal"
        override val detail: String =
            "the name of a parameter must match [A-Za-z_][A-Za-z0-9_]*; '$parameter' does not"
    }

    /**
     * A name is not the product's to give.
     *
     * It begins with one of the prefixes the product owns, so it is a name the product has
     * already given to something of its own.
     *
     * ## Why this is a different word than the shape of the name
     *
     * Because the two rules are fixed by DIFFERENT owners: the shape is the rule of the
     * alphabet, and the prefixes are the rule of the product's own namespaces. A caller that
     * sent `9mal` has to fix the spelling, and a caller that sent `PIPELINE_TARGET` has to
     * fix the NAME, and a word that says both sends both to look in the same place.
     */
    data class TheNameIsReserved(val parameter: String) : RunInputsRefusal {
        override val reason: String = "the-parameter-name-is-reserved"
        override val detail: String =
            "the name of a parameter may not begin with PIPELINE_, PIPELINEK_ or DURABLE_SH_; " +
                "'$parameter' does"
    }

    /**
     * A delivered value names a parameter the declaration does not declare.
     */
    data class TheParameterIsUnknown(val parameter: String) : RunInputsRefusal {
        override val reason: String = "the-parameter-is-unknown"
        override val detail: String =
            "the parameter '$parameter' was delivered and the pipeline does not declare it"
    }

    /**
     * A parameter the declaration requires was not delivered.
     *
     * The obligation is the `required` of the declaration and it is NOT read from the default:
     * a required parameter has to be delivered even when it carries a default, and an optional
     * parameter without a default that is not delivered stays absent instead of being refused
     * here.
     */
    data class TheParameterIsMissing(val parameter: String) : RunInputsRefusal {
        override val reason: String = "the-parameter-is-missing"
        override val detail: String =
            "the parameter '$parameter' is required by the declaration, so it has to be delivered"
    }

    /**
     * A delivered value does not fit the type of its parameter.
     *
     * The [expected] is the type the declaration names, so the caller knows what it has to
     * deliver instead. A default that does not fit its own type is NOT this refusal: it is a
     * defect of the declaration, and the declaration is checked first.
     */
    data class TheValueHasTheWrongType(
        val parameter: String,
        val expected: String,
    ) : RunInputsRefusal {
        override val reason: String = "the-parameter-has-the-wrong-type"
        override val detail: String =
            "the value of the parameter '$parameter' does not fit the type '$expected'"
    }

    /**
     * A declared constraint is outside the vocabulary the product can judge.
     *
     * The declaration travelled as data and declares a constraint that does not apply to the
     * parameter's type, contradicts itself, names a pattern outside the bounded dialect, or
     * carries an empty or blank closed set. The [parameter] names which declaration; [constraint]
     * names the constraint family; [why] says what is wrong with it.
     */
    data class TheConstraintIsNotLegal(
        val parameter: String,
        val constraint: String,
        val why: String,
    ) : RunInputsRefusal {
        override val reason: String = "the-parameter-constraint-is-not-legal"
        override val detail: String =
            "the constraint '$constraint' of the parameter '$parameter' is not legal: $why"
    }

    /**
     * A declared default breaks a constraint the same declaration states.
     *
     * The default is part of the declaration and the declaration is judged before any value
     * exists: a default that does not satisfy its own constraint is a defect of the author and
     * never of the caller. [constraint] names the constraint family and [expected] states the
     * rule the default would have to satisfy.
     */
    data class TheDefaultBreaksAConstraint(
        val parameter: String,
        val constraint: String,
        val expected: String,
    ) : RunInputsRefusal {
        override val reason: String = "the-parameter-default-breaks-a-constraint"
        override val detail: String =
            "the default of the parameter '$parameter' breaks the constraint '$constraint': expected $expected"
    }

    /**
     * A condition of a parameter reads a parameter the declaration does not declare.
     *
     * A condition reads other parameters by name, and a name the declaration does not declare
     * is a name nobody can resolve: the condition could never be evaluated, so the
     * declaration is refused instead of being read with the name ignored. The [referenced]
     * names the parameters it reads, and the [parameter] names the declaration that reads
     * them.
     */
    data class TheConditionReferencesAnUndeclaredParameter(
        val parameter: String,
        val referenced: String,
    ) : RunInputsRefusal {
        override val reason: String = "the-condition-references-an-undeclared-parameter"
        override val detail: String =
            "the condition of the parameter '$parameter' reads the parameter(s) $referenced, " +
                "which the declaration does not declare"
    }

    /**
     * A comparison of a condition cannot relate its two sides.
     *
     * The [why] says which of the two sides cannot be related, and the [parameter] names the
     * declaration that states the comparison. A comparison that could never hold is a defect
     * of the author, and it is refused instead of being read as a rule that never fires.
     */
    data class TheConditionComparesIncompatibleTypes(
        val parameter: String,
        val why: String,
    ) : RunInputsRefusal {
        override val reason: String = "the-condition-compares-incompatible-types"
        override val detail: String =
            "the condition of the parameter '$parameter' compares sides that cannot be " +
                "compared: $why"
    }

    /**
     * The conditions of the declaration depend on each other in a cycle.
     *
     * The [cycle] names the parameters it goes through, so the author sees which
     * declarations have to change. A cycle has no resolution order, and a condition that
     * reads a value nobody could resolve is a rule nobody could keep.
     */
    data class TheConditionFormsACycle(val cycle: String) : RunInputsRefusal {
        override val reason: String = "the-condition-forms-a-cycle"
        override val detail: String =
            "the conditions of the declaration depend on each other in a cycle: $cycle"
    }

    /**
     * A value was delivered for a parameter that is not part of the run.
     *
     * A parameter whose condition does not hold is INACTIVE: it is not part of this run, it
     * carries no value and it is not exported. A value delivered for it is a value the run
     * has nowhere to put, and it is refused by name instead of being ignored.
     */
    data class TheParameterIsInactive(val parameter: String) : RunInputsRefusal {
        override val reason: String = "the-parameter-is-inactive"
        override val detail: String =
            "the parameter '$parameter' is not part of this run because its condition does " +
                "not hold, so no value can be delivered for it"
    }

    /**
     * A delivered value or an effective default breaks a constraint its parameter declares.
     *
     * The value fits the type of the parameter and does not satisfy one of its declarative
     * constraints. [constraint] names the constraint family and [expected] states the rule; the
     * value itself is not echoed in the detail, so a refusal cannot publish a value the caller
     * sent.
     */
    data class TheValueBreaksAConstraint(
        val parameter: String,
        val constraint: String,
        val expected: String,
    ) : RunInputsRefusal {
        override val reason: String = "the-parameter-value-breaks-a-constraint"
        override val detail: String =
            "the value of the parameter '$parameter' breaks the constraint '$constraint': expected $expected"
    }

    /**
     * A parameter takes its texts from a provider and no options in effect answer it.
     *
     * The options of a parameter that declares a provider are the ones a provider answered
     * for the values this run carries, and a run whose values are not checked against the
     * options in effect is a run whose set nobody knows. The [why] names which case it was:
     * that no options answer the declaration, that they were resolved by another provider,
     * or that they were resolved for other values of a dependency.
     */
    data class TheOptionsWereNotResolved(
        val parameter: String,
        val why: String,
    ) : RunInputsRefusal {
        override val reason: String = "the-options-were-not-resolved"
        override val detail: String =
            "the parameter '$parameter' takes its texts from an option provider, and the " +
                "options in effect do not answer it: $why"
    }

    /**
     * The value of a parameter is not one of the options in effect.
     *
     * The options in effect are the ones the provider offers NOW, and a value outside them
     * is an option that went stale: it was offered before and is not offered any more, or it
     * was never offered at all. The value itself is not echoed, so the refusal cannot
     * publish what the caller delivered.
     */
    data class TheOptionIsStale(val parameter: String) : RunInputsRefusal {
        override val reason: String = "the-option-is-stale"
        override val detail: String =
            "the value of the parameter '$parameter' is not one of the options in effect, so " +
                "the option it names is stale"
    }
}
