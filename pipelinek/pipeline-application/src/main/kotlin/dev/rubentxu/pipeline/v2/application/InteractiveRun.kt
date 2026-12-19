package dev.rubentxu.pipeline.v2.application

import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import dev.rubentxu.pipeline.v2.dsl.ParameterDescription
import dev.rubentxu.pipeline.v2.service.ServiceRefusal
import java.nio.file.Path

/**
 * The interactive session of a run, from the invocation to the values the run is started with.
 *
 * ## Where the DECLARATION comes from
 *
 * From the APPROVED MANIFEST of the script, read by the describer the service reads it with
 * ([ApprovedManifestDescriber]). The reason is the ORDER of the two facts: the plan of a run
 * is built while the script is evaluated, from the values the invocation delivered, so the
 * questions have to be asked BEFORE the compilation that builds the plan — and the
 * declaration is a product of that compilation. The manifest is how this engine describes
 * the parameters of a script WITHOUT evaluating its body, and it is the same document the
 * service describes the script with.
 *
 * ## What the DESCRIPTOR is
 *
 * The document the engine publishes for a declaration ([ParameterDescription.of]) **without a
 * form**: the one the session reads the name, the explanation and the accepted texts of a
 * parameter from. It is NOT the document `validate --describe-parameters` prints, because
 * that one carries the presentation of the pipeline and the approved manifest does not: the
 * form is not part of the contract the manifest approves. The service publishes the
 * descriptor of a script WITH the form it declares; this session publishes it without one,
 * and therefore asks without a label.
 *
 * ## What the session does NOT read from the manifest
 *
 * The PRESENTATION. The manifest carries the declaration — the types, the obligations, the
 * conditions and the explanations — and not the form a pipeline declares for it, because the
 * form is not part of the contract the manifest approves. The prompts are therefore rendered
 * without the label of a form, and the session does not invent them: a prompt that carried a
 * label nobody declared would be a second source of truth.
 */
internal object InteractiveRun {

    /**
     * The values the run is started with: the ones the invocation delivered plus the answers
     * the operator gave.
     *
     * @throws CommandRefused when the script cannot be described, when the invocation cannot
     *   ask, or when the judge refuses the values
     */
    fun answer(config: CliFlags): Map<String, String> {
        val delivered = RunParameters.delivered(config)
        val declaration = declarationOf(config.scriptPath)
        // The descriptor of a declaration the describer already judged: the judgment of
        // `ParameterDescription.of` is the same one the describer applied, so it cannot
        // refuse a declaration that arrived here.
        val descriptor = ParameterDescription.of(declaration, null)
        return InteractiveParameters.answer(
            declaration = declaration,
            descriptor = descriptor,
            delivered = delivered,
            source = TerminalParameterAnswers(),
        )
    }

    /**
     * The declaration the approved manifest of the script at [scriptPath] carries.
     *
     * The manifest is admitted by the SAME rule the service admits a script by: a name
     * inside a root, never a path. The root here is the directory the script sits in, and
     * the name is the name of the script, so the manifest beside it is the one that is
     * read.
     */
    private fun declarationOf(scriptPath: String): List<ParameterSpec> {
        val absolute = Path.of(scriptPath).toAbsolutePath().normalize()
        val root = absolute.parent
        val name = absolute.fileName?.toString().orEmpty()
        val describer = ApprovedManifestDescriber(
            ServiceStartAdmission(scriptsRoot = root, workspacesRoot = null),
        )
        return when (val describing = describer.describe(name)) {
            is ServiceParameterDescribing.Described -> describing.contract
            is ServiceParameterDescribing.Refused -> refused(describing.refusal)
        }
    }

    /**
     * The refusal of a description the engine did not give.
     *
     * The WORD of the refusal is the one the describer declared, and the detail says which
     * rule it was. The refusal of the admission of the script carries the kind of the
     * service's own vocabulary, because that is the word the service declares for it.
     */
    private fun refused(refusal: ServiceRefusal): Nothing = when (refusal) {
        is ServiceRefusal.DescribeParametersRefused ->
            ParameterRefusal.againstDescription(refusal.reason, refusal.detail)

        else -> ParameterRefusal.againstDescription(
            reason = refusal.kind,
            detail = "the script was not admitted for a description: ${refusal.payload}",
        )
    }
}
