package dev.rubentxu.pipeline.v2.application

/**
 * The SNAPSHOT that carries the parameters of a run, and the refusals it may earn.
 *
 * ## What the snapshot is
 *
 * The file the service writes for the child it launches, with the values the client
 * delivered and the schema of the document in it. The child reads it once, at its start,
 * and the reader decides what it says.
 *
 * ## Why the decision is a TYPED answer
 *
 * Because the refusal travels to the operator as a sentence, and a sentence built by hand
 * at each place that refuses is a sentence each place writes in its own words. The typed
 * refusal carries the WORD of the rule that broke and the DETAIL that says which rule it
 * was, and the carrier of the refusal says it once.
 *
 * ## What the refusal does NOT carry
 *
 * The CONTENT of the document: neither the values it delivers nor the schema it speaks.
 * The values are the caller's own text, and the schema is the document's own, and a
 * refusal that echoed either of them would publish what the caller delivered to whoever
 * reads the refusal. What the refusal carries is the word of the rule and the FILE the
 * operator has to fix.
 */
internal sealed interface RunInputsSnapshotOutcome {

    /** The snapshot carries values this build reads. */
    data class Accepted(val values: Map<String, String>) : RunInputsSnapshotOutcome

    /** The snapshot is refused, and the refusal says which rule it broke. */
    data class Refused(val refusal: RunInputsSnapshotRefusal) : RunInputsSnapshotOutcome
}

/**
 * The rules a snapshot of the parameters of a run may break.
 *
 * ## Why the reasons are WORDS and not exceptions
 *
 * Because the refusal travels to the operator as a sentence: a word says which rule broke
 * in a form a reader can compare with the other refusals of the product.
 *
 * ## Why every refusal names the FILE
 *
 * Because the file is what the operator has to fix. A snapshot this build cannot read is a
 * file that is absent, that speaks another schema, that is not a document at all or that
 * carries something other than a set of values, and the path is what tells them which one.
 */
internal sealed interface RunInputsSnapshotRefusal {

    /** The word that names the rule that was broken. */
    val reason: String

    /** The sentence that says which rule it was, in prose. */
    val detail: String

    /**
     * The snapshot speaks a schema this build does not read.
     *
     * The schema the snapshot speaks is NOT among the facts of this refusal: it is the
     * content of the document, and the refusal names the schema THIS build reads instead,
     * which is the one the operator can act on.
     */
    data class TheSnapshotSpeaksAnotherSchema(val path: String) : RunInputsSnapshotRefusal {
        override val reason: String = "the-snapshot-speaks-another-schema"
        override val detail: String =
            "the file '$path' speaks a schema this build does not read; " +
                "this build reads '${RunInputsReader.SCHEMA}'"
    }

    /**
     * The file cannot be read.
     *
     * The [why] is the KIND of the failure and not its text: the text of an I/O failure is
     * the path of the file and whatever the machine said about it, and the kind is what
     * says whether the file is absent or unreadable.
     */
    data class TheSnapshotCannotBeRead(val path: String, val why: String) : RunInputsSnapshotRefusal {
        override val reason: String = "the-snapshot-cannot-be-read"
        override val detail: String = "the file '$path' could not be read: $why"
    }

    /** The file is not a document this build reads. */
    data class TheSnapshotIsNotADocumentThisBuildReads(val path: String) : RunInputsSnapshotRefusal {
        override val reason: String = "the-snapshot-is-not-a-document-this-build-reads"
        override val detail: String = "the file '$path' is not a document this build reads"
    }

    /** The snapshot carries no set of values. */
    data class TheSnapshotCarriesNoValues(val path: String) : RunInputsSnapshotRefusal {
        override val reason: String = "the-snapshot-carries-no-values"
        override val detail: String = "the file '$path' does not carry a set of values"
    }
}
