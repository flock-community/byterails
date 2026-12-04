byterails {
    allow("java.lang")
    slice {
        exported("api")
        pkg("api")
        pkg("domain") { allow("api") }
    }
}
