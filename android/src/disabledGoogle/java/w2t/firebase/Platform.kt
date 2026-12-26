package w2t.firebase

// Offline QA and non-production variants do not initialize Firebase or access production.
internal fun googleProvider(): GoogleProvider? = null
