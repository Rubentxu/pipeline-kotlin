package dev.rubentxu.pipeline.v2.service

import dev.rubentxu.pipeline.v2.domain.ParameterSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder

/**
 * The contract as a FIELD of a service line: where the declaration sits in the line, when
 * the key is written and what its absence means.
 *
 * Only this edge is decided here. The shape of one declaration, the legacy spellings the
 * first version of the wire wrote and the text the digest hashes live in
 * [ParameterContractCodec], because that codec also serves a reader that is not a line —
 * the approved manifest reads one declaration at a time under a stricter rule. What is
 * not decided here either is stated once, at the dispatch: the verb that opens the line
 * still belongs to [ServiceCodec], and this object receives a line whose operation is
 * already known.
 *
 * ## The key, confined here
 *
 * The name `parameterContract`, the rule that an empty contract writes no key and the
 * reading of the field are one topic: a line that carries the declaration. A consumer
 * that needs the declaration itself — its encoding, its digest or one specification
 * read on its own — asks [ParameterContractCodec]; a consumer that speaks a line asks
 * here.
 *
 * ## Absence is not rejection
 *
 * A start line without the field carries no declaration, and that is the request that
 * always was: it reads as the empty contract. A field that is present and holds a shape
 * the protocol does not admit reads as null, and the caller refuses the line as
 * malformed. Keeping the two apart matters because the first answer is a fact about
 * the request and the second is a refusal about the line, and collapsing them would
 * either refuse every declarationless start or accept a declaration nobody read.
 */
internal object ContractFields {

    /** The key the declaration travels under in a start line. */
    private const val FIELD: String = "parameterContract"

    /**
     * The shape [contract] travels as: an ARRAY of objects, one per parameter, in the order
     * the contract declares them, read by [ParameterContractCodec] in the shape the first
     * version of the wire wrote whenever that shape can state the declaration whole.
     */
    fun encode(contract: List<ParameterSpec>): JsonArray = ParameterContractCodec.encode(contract)

    /**
     * The identity of [contract]: the digest [ParameterContractCodec.digest] names it with,
     * unchanged by the field this object owns — the declaration is hashed, never the line
     * that carries it.
     */
    fun digest(contract: List<ParameterSpec>): String = ParameterContractCodec.digest(contract)

    /**
     * The declaration [request] carries under [FIELD], or null when it carries a shape the
     * protocol does not admit.
     *
     * An absent field is the empty declaration. A present field is read by the adapter
     * [ParameterContractCodec.decodeParameterContract] documents: the first version of the
     * wire is read as the declaration it names, and a field the shape does not name is a
     * shape the protocol does not admit. Whether the declaration is one the product can
     * check a value against is a rule, and the service refuses it by name — never here.
     */
    fun decodeStartField(request: JsonObject): List<ParameterSpec>? {
        val element = request[FIELD] ?: return emptyList()
        return ParameterContractCodec.decodeParameterContract(element)
    }

    /**
     * Writes the declaration under [FIELD] into this document — only when the contract
     * declares a parameter, so a start that knows no declaration writes the line it
     * always wrote and carries no key.
     */
    fun JsonObjectBuilder.putStartField(contract: List<ParameterSpec>) {
        if (contract.isNotEmpty()) {
            put(FIELD, encode(contract))
        }
    }
}
