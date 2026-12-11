package fixtures.app

// The entry point of the fixture application, for the declarations that name a class: Bootstrap, its
// nested class and the file class BootstrapKt all use Application, which lies in the same package.
class Bootstrap {
    fun run(): String = Application().start()

    class Inner {
        fun go(): String = Application().start()
    }
}

fun main() {
    println(Application().start())
}
