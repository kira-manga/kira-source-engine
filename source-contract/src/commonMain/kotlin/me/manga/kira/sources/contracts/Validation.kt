package me.manga.kira.source.contracts

import me.manga.kira.source.contracts.model.SourceConfigDocument

/**
 * Schema + referential validation of a parsed [SourceConfigDocument], run before any source from it
 * is trusted. Distinct from signature verification, which proves the bytes are authentic:
 * validation proves the *content* is well-formed and references only strategies this
 * build ships. A document that fails validation is rejected wholesale and the previous good document
 * (cached, else bundled) stays active.
 */
public interface SourceConfigValidator {
    public fun validate(document: SourceConfigDocument): ValidationResult
}

/**
 * Outcome of validation. [errors] is empty iff [isValid]. Per-source problems are reported as
 * messages keyed by api in the text so each bad stanza is individually diagnosable.
 *
 * Acceptance is **all-or-nothing**: `IncrementalSourceCatalogManager` rejects the entire candidate
 * when any error exists. No per-source drop or tier merge is implemented; the complete previous
 * tier remains active.
 */
public data class ValidationResult(
    public val isValid: Boolean,
    public val errors: List<String> = emptyList(),
) {
    public companion object {
        public val OK: ValidationResult = ValidationResult(isValid = true)

        public fun failed(errors: List<String>): ValidationResult =
            ValidationResult(isValid = false, errors = errors)
    }
}
