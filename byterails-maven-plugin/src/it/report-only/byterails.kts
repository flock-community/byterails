byterails {
    allow("java.lang")
    allow("java.time")
    pkg("domain")
    pkg("infra") {
        allow("domain")
        exclusive("java.util")
    }
}
