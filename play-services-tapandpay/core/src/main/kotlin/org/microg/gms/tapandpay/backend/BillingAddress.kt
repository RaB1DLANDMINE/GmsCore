/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */
package org.microg.gms.tapandpay.backend

import org.json.JSONObject
import org.microg.gms.tapandpay.backend.proto.*
import java.io.IOException
import java.util.Locale

enum class BillingAddressField(val reference: Int) {
    RECIPIENT(2), LINE1(3), LINE2(4), LOCALITY(5), ADMIN_AREA(6), POSTAL_CODE(7),
    PHONE(8), SORTING_CODE(9), DEPENDENT_LOCALITY(10), ORGANIZATION(11)
}

data class BillingAddressFieldSpec(val field: BillingAddressField, val required: Boolean, val readonly: Boolean, val initial: String) {
    override fun toString() = "BillingAddressFieldSpec(field=$field, required=$required, readonly=$readonly)"
}

data class BillingAddressSpec(val countryCode: String, val fields: List<BillingAddressFieldSpec>, val unsupported: String? = null) {
    override fun toString() = "BillingAddressSpec(country=$countryCode, fields=${fields.map { it.field }}, supported=${unsupported == null})"
}

class BillingAddressInput(val values: Map<BillingAddressField, String>) {
    override fun toString() = "BillingAddressInput(redacted)"
}

class BillingAddressInputException(val field: BillingAddressField) : IOException("Invalid billing address ${field.name}")

/** icnp.o/icoe: initial country metadata is sufficient for one country's manual-address form. */
class BillingAddressPage(val form: BillingAddressForm) {
    private val defaults = form.options.getOrNull(form.selected_option ?: 0)?.result ?: form.defaults ?: BillingAddressResult()
    private val initialAddress = defaults.address ?: BillingPostalAddress()

    fun requirements(): BillingAddressSpec {
        val json = try {
            JSONObject(form.country_metadata_json.orEmpty())
        } catch (_: Exception) {
            return BillingAddressSpec("", emptyList(), "Google did not supply usable billing-address country metadata.")
        }
        val metadataCountry = json.optString("id").split('/').getOrNull(1)?.substringBefore("--")?.uppercase(Locale.ROOT).orEmpty()
        val country = initialAddress.country_code?.takeIf(String::isNotBlank)?.uppercase(Locale.ROOT) ?: metadataCountry
        val unsupported = when {
            country.length != 2 || country.any { it !in 'A'..'Z' } -> "The billing-address country could not be determined."
            metadataCountry != country -> "This billing-address country requires additional formatting metadata."
            form.allowed_countries.isNotEmpty() && form.allowed_countries.none { it.equals(country, true) } -> "The initial billing-address country is not allowed by this form."
            form.additional_fields.isNotEmpty() -> "This billing-address page requests additional custom fields that are not implemented yet."
            !form.optional_address_label.isNullOrEmpty() -> "This billing-address page requests an optional-address control that is not implemented yet."
            form.mode in listOf(2, 3, 4) -> "This billing-address form uses a read-only address-selection mode that is not implemented yet."
            form.mode != null && form.mode !in 0..4 -> "This billing-address form uses an unknown mode."
            else -> null
        }
        if (unsupported != null) return BillingAddressSpec(country, emptyList(), unsupported)
        val format = json.optString("fmt")
        if (format.isBlank()) return BillingAddressSpec(country, emptyList(), "Google did not supply a billing-address field format.")
        if (Regex("%([A-Z])").findAll(format).any { it.groupValues[1].single() !in "NOACSZXD" }) {
            return BillingAddressSpec(country, emptyList(), "Google requested an unsupported billing-address field type.")
        }
        val required = json.optString("require")
        val visible = linkedSetOf(BillingAddressField.RECIPIENT)
        Regex("%([A-Z])").findAll(format).forEach { match ->
            when (match.groupValues[1]) {
                "N" -> visible.add(BillingAddressField.RECIPIENT)
                "O" -> visible.add(BillingAddressField.ORGANIZATION)
                "A" -> { visible.add(BillingAddressField.LINE1); visible.add(BillingAddressField.LINE2) }
                "C" -> visible.add(BillingAddressField.LOCALITY)
                "S" -> visible.add(BillingAddressField.ADMIN_AREA)
                "Z" -> visible.add(BillingAddressField.POSTAL_CODE)
                "X" -> visible.add(BillingAddressField.SORTING_CODE)
                "D" -> visible.add(BillingAddressField.DEPENDENT_LOCALITY)
            }
        }
        if (form.show_phone == true) visible.add(BillingAddressField.PHONE)
        val chars = mapOf(BillingAddressField.LINE1 to 'A', BillingAddressField.LOCALITY to 'C',
            BillingAddressField.ADMIN_AREA to 'S', BillingAddressField.POSTAL_CODE to 'Z',
            BillingAddressField.SORTING_CODE to 'X', BillingAddressField.DEPENDENT_LOCALITY to 'D',
            BillingAddressField.ORGANIZATION to 'O')
        return BillingAddressSpec(country, visible.filter { it.reference !in form.hidden_fields }.map { field ->
            BillingAddressFieldSpec(field, field == BillingAddressField.RECIPIENT || chars[field]?.let(required::contains) == true,
                field.reference in form.readonly_fields, initial(field))
        })
    }

    private fun initial(field: BillingAddressField): String = when (field) {
        BillingAddressField.RECIPIENT -> initialAddress.recipient.orEmpty()
        BillingAddressField.ORGANIZATION -> initialAddress.organization.orEmpty()
        BillingAddressField.LINE1 -> initialAddress.address_lines.firstOrNull().orEmpty()
        BillingAddressField.LINE2 -> initialAddress.address_lines.drop(1).joinToString("\n")
        BillingAddressField.LOCALITY -> initialAddress.locality.orEmpty()
        BillingAddressField.ADMIN_AREA -> initialAddress.admin_area.orEmpty()
        BillingAddressField.POSTAL_CODE -> initialAddress.postal_code.orEmpty()
        BillingAddressField.SORTING_CODE -> initialAddress.sorting_code.orEmpty()
        BillingAddressField.DEPENDENT_LOCALITY -> initialAddress.dependent_locality.orEmpty()
        BillingAddressField.PHONE -> defaults.phone.orEmpty()
    }

    fun result(input: BillingAddressInput?): BillingAddressResult {
        val spec = requirements()
        spec.unsupported?.let { throw IOException(it) }
        val values = spec.fields.associate { field ->
            val value = if (field.readonly) field.initial else input?.values?.get(field.field).orEmpty()
            if (field.required && value.isBlank() || value.length > 500) throw BillingAddressInputException(field.field)
            field.field to value.trim()
        }
        // Start from the full initial address: preserve hidden/read-only and unknown fields.
        val metadataLanguage = runCatching { JSONObject(form.country_metadata_json.orEmpty()).optString("lang") }.getOrNull()
        var address = initialAddress.copy(country_code = spec.countryCode,
            language_code = initialAddress.language_code?.takeIf(String::isNotBlank) ?: metadataLanguage?.takeIf(String::isNotBlank))
        if (BillingAddressField.RECIPIENT in values) address = address.copy(recipient = values[BillingAddressField.RECIPIENT])
        if (BillingAddressField.ORGANIZATION in values) address = address.copy(organization = values[BillingAddressField.ORGANIZATION])
        if (BillingAddressField.LOCALITY in values) address = address.copy(locality = values[BillingAddressField.LOCALITY])
        if (BillingAddressField.ADMIN_AREA in values) address = address.copy(admin_area = values[BillingAddressField.ADMIN_AREA])
        if (BillingAddressField.POSTAL_CODE in values) address = address.copy(postal_code = values[BillingAddressField.POSTAL_CODE]?.uppercase(Locale.ROOT))
        if (BillingAddressField.SORTING_CODE in values) address = address.copy(sorting_code = values[BillingAddressField.SORTING_CODE])
        if (BillingAddressField.DEPENDENT_LOCALITY in values) address = address.copy(dependent_locality = values[BillingAddressField.DEPENDENT_LOCALITY])
        if (BillingAddressField.LINE1 in values || BillingAddressField.LINE2 in values) {
            val first = values[BillingAddressField.LINE1] ?: initial(BillingAddressField.LINE1)
            val rest = values[BillingAddressField.LINE2] ?: initial(BillingAddressField.LINE2)
            address = address.copy(address_lines = (listOf(first) + rest.lines()).filter(String::isNotBlank))
        }
        return defaults.copy(address = address, omitted = null,
            form_id = if (form.identity != null) form.identity.id.orEmpty() else form.id.orEmpty(),
            numeric_id = if (form.identity != null) form.identity.numeric_id ?: 0L else form.numeric_id ?: 0L,
            form_token = if (form.identity != null) form.identity.token else form.token,
            phone = values[BillingAddressField.PHONE] ?: defaults.phone,
            additional_results = emptyList())
    }
}
