package fixtures.app.domain

import fixtures.lib.web.*

/** Brings its types in without an import of its own: through a wildcard, and by writing the name out in full. */
class Invoice(private val template: RestTemplate) {
    fun send(): String = template.get("invoices")

    fun manager(): fixtures.lib.persistence.EntityManager? = null
}
