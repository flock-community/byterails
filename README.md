# byterails

Whitelist-based architecture guardrails for JVM projects, checked on bytecode.

byterails reads the compiled class files of a module and fails the build when a class references
something its package was never allowed to reference. One rules file at the root of the
project lists which packages may exist, what each of them may use, and how their classes must be
named. Anything the file does not mention is a violation.

The rules file comes in two variations with one language: `byterails.kts`, a Kotlin script, in which
the rules can be programmed, and `byterails.dsl`, the same file without the programming, see
[A declarative rules file](#a-declarative-rules-file). This document writes `byterails.kts`; everything
it says about the rules file holds for both.

Because it works on class files, one rule set covers Kotlin, Java and any other JVM language in the
same module, and the references it checks are the ones the compiler actually emitted.

## Installing

The artifacts are published to Maven Central under the group `community.flock.byterails`:
`byterails-dsl` with the rule model, the `byterails { }` DSL, the `byterails.kts` script definition and the reader of `byterails.dsl`,
`byterails-core` with the bytecode analysis, the checker and the loader of the rules file, `byterails-rules` with
the rule sets described under [Base rules](#base-rules) and [Default rules](#default-rules), `byterails-gradle-plugin` with the
plugin id `community.flock.byterails`, and `byterails-maven-plugin`. Both plugins put the core and the
rule sets on the tool classpath. A project that uses the library directly depends on
`byterails-core`, which brings the DSL with it, and on `byterails-rules` when it applies a base or default rule
set; a rule set of its own needs `byterails-dsl` only. Everything is compiled for Java 17, so the build
that runs the check needs JDK 17 or newer; the class files it reads may target another version.
The Gradle plugin is resolved from Maven Central rather than the plugin portal, so add it to the plugin
repositories once:

```kotlin
// settings.gradle.kts
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}
```

IntelliJ IDEA resolves `byterails.kts` files, with completion and the DSL's documentation, once the
script definition is on the classpath of a module of the project. The definition lives in
`byterails-dsl`, which carries no bytecode analysis and no script host. The plugins keep the tool off
the project classpath, so add `byterails-rules`, which brings the DSL with it, where the IDE looks,
without shipping it:

```kotlin
// build.gradle.kts
dependencies {
    compileOnly("community.flock.byterails:byterails-rules:0.1.0")
}
```

```xml
<!-- pom.xml -->
<dependency>
  <groupId>community.flock.byterails</groupId>
  <artifactId>byterails-rules</artifactId>
  <version>0.1.0</version>
  <scope>provided</scope>
</dependency>
```

The definition applies to every file whose name ends in `byterails.kts`, so a module's `byterails.kts`
and a qualified `orders.byterails.kts` are both recognised. A `byterails.dsl` needs none of this: it
is edited with the language server for `.dsl` files, in any editor.

## The rules file

```kotlin
// byterails.kts
byterails {
    // Root rules are inherited by every declared package. Nothing is allowed implicitly,
    // so a Kotlin project starts with the three prefixes its compiler writes into every class.
    allow("kotlin")
    allow("java.lang")
    allow("org.jetbrains.annotations")
    allow("java.util")
    allow("java.time")

    // Entry point and wiring only. A declared subtree may always reference itself,
    // so this package can reach every layer; that right is not inherited by its sub-packages.
    pkg("com.acme") {
        allow("org.springframework.boot")
        allow("org.springframework.context")
    }

    pkg("com.acme.domain") {
        deny("java.util.concurrent")   // narrows the inherited java.util
    }

    pkg("com.acme.application") {
        allow("com.acme.domain")
        exclusive("org.springframework.transaction")
        naming { endsWith("UseCase") }
    }

    pkg("com.acme.infra.persistence") {
        allow("com.acme.domain")
        allow("com.acme.application")
        exclusive("org.jooq")
        naming { endsWith("Repository") }
    }

    pkg("com.acme.infra.web") {
        allow("com.acme.application")
        exclusive("org.springframework.web")
        naming {
            endsWith("Controller")
            endsWith("Advice")
        }
    }
}
```

| Concept | Meaning |
| --- | --- |
| `pkg("a.b")` | The package `a.b` and its sub-packages may exist. A class in a package no declaration covers is a violation. The subtree may always reference itself. A package declared more than once is one declaration with the rules of all of them, see [Adding to a rule set](#adding-to-a-rule-set). |
| `allow("x.y")` | Classes in this subtree may reference anything under `x.y`. Local to the subtree; says nothing about other packages. |
| `deny("x.y")` | Classes in this subtree may not reference anything under `x.y`. Deny wins over allow, whatever the prefix length and wherever it was declared. |
| `exclusive("x.y")` | An allow for this subtree plus a deny for every other declared package. It belongs in a `pkg` block; at the top of the file it is an error, since no package would own it. Packages that claim the same prefix own it together: each of them may use it and no other package may. Claims on overlapping prefixes that are not the same are an error at load time, unless one lies inside the other and claims part of what the outer one owns. |
| Inheritance | A package's effective rules are its own plus those of every enclosing declaration and the root block. A child may add allows and may deny what it inherited. `isolated()` and `flat()` cut the chain, as described below. |
| Matching | Prefixes match on dot boundaries: `com.acme.domain` covers `com.acme.domain.model`, not `com.acme.domainservice`. A prefix may name a class: `deny("java.lang.System")` covers that class and its nested classes. |
| `naming { }` | Patterns on the simple class name: `endsWith("x")`, `startsWith("x")` and `matches("regex")`, where the regular expression must match the whole name. A class passes when one pattern matches. A Kotlin file class is tested without its `Kt` suffix, under the name of its file: `OrderPort.kt` with top-level functions compiles to `OrderPortKt` and passes `endsWith("Port")`. A declaration takes one naming block, and a package without one uses that of the nearest enclosing declaration. Nested classes, compiler-generated classes, `package-info` and classes carrying an annotation named `Generated` that is kept in the class file are skipped. |
| `isolated()` | Inherit nothing, not even the root block: classes in this subtree may reference only what the block itself lists, and the subtree. The [base rules](#base-rules) are the one exception: they apply to every package, so with `kotlin` or `java` applied an isolated package may use the standard library without listing it. |
| `flat()` | The package itself only: a class in a sub-package is undeclared unless another declaration covers it, and such a declaration inherits neither rules nor naming from the flat one. A class directly in the package can still be named relative to the base package, `allow("app.Config")` for a flat `app`, as long as its name starts with a capital letter. |
| `pkg("a.b.Main")` | A declaration may name a class: then it covers that class, its nested classes and the class Kotlin compiles the top-level functions of `Main.kt` into, `MainKt`, which together are the file `Main.kt`. Those classes get the rules of this declaration instead of those of their package, so one class can be held to rules of its own, such as the entry point of an application. Like a sub-package it inherits from the package around it unless that is `flat()` or it is `isolated()` itself, and it may reference the rest of its package only through an allow. A declaration whose last segment starts with a capital letter and that covers no class is a warning: it names a class that is not there. A file renamed with `@file:JvmName` is not recognised. |
| `basePackage { }` | The base package itself, as configured in the build; usually `flat()`, so it holds the entry point and its siblings stay separate subtrees. |
| `allowAnything()` | Classes in this subtree may reference anything at all, short of what the root block denies and what another package owns. For the entry point and the wiring. |

Every reference from a class in package P to a type T is decided in this order: T inside P's own
declaration, T exclusive to another package, a deny in P's effective rules, an allow in P's effective
rules, otherwise not allowed. The last branch is what makes byterails a whitelist.

A rules file calls `byterails { }` once. The file is validated before any class file is read. Two naming
blocks for one package, clashing exclusives, an exclusive at the top of the file, allows that can never apply
because a deny or another package's exclusive covers them, malformed prefixes, a naming block that is
empty, repeated or holds an invalid regular expression, and a second `slice { }` block fail the build,
every problem of the file in one run, each with the line it is on. Cycles between declared packages and
rules on Kotlin names that compile to Java ones, such as `kotlin.collections`, are warnings: they are
printed as `byterails: warning: ...` and counted in the summary line, and the check goes on.

```
byterails: 2 problems in byterails.kts
  byterails.kts:7: allow("java.util.concurrent") in pkg("com.acme.domain") can never apply: it is shadowed by deny("java.util") in the root block at byterails.kts:4, and deny always wins
      allow("java.util.concurrent")
  byterails.kts:17: pkg("com.acme.domain") has two naming blocks; the first is at byterails.kts:6, and a package takes one
      pkg("com.acme.domain") { naming { endsWith("Entity") } }
```

### Rules without effect

byterails is a whitelist, so an allow that nothing uses is a door left open: no code needs it today,
and code that walks through it later passes the check unnoticed. After the classes are read, every
`allow` and `allowAnything()` the rules file wrote that permitted no reference of any class it applies
to is a warning, at the line it is on:

```
byterails: warning: /work/shop/byterails.kts:6: allow("java.time") in the root block is never used: no class it applies to references java.time, so it has no effect and can be removed
byterails: warning: /work/shop/byterails.kts:21: allow("org.jooq") in pkg("infra.persistence") is never used: no class it applies to references org.jooq, so it has no effect and can be removed
byterails: warning: /work/shop/byterails.kts:34: allow("api") in pkg("application") of slice { } is never used: no class it applies to references api of its slice, so it has no effect and can be removed
byterails: 0 violations in 1,204 classes, 17 packages, 3 warnings
```

| | |
| --- | --- |
| Used | An allow is used when a class under the block it stands in, or under a package that inherits it, references something it allows and nothing decided that reference before it: not the package's own subtree, an exclusive of another package or a deny. Two allows that both cover a reference, such as `allow("java")` and `allow("java.util")`, are both used. |
| Slices | A line of the `slice { }` block is used when one slice uses it, and is reported once otherwise. |
| Left alone | The rules of [base](#base-rules) and [default](#default-rules) rule sets, which the file did not write, the allows that `exported` derives, `deny` and `exclusive`, which guard against code that is not there, and the rules of a block that an earlier warning already says reaches no class. A run without classes reports nothing. |
| Which runs judge | An allow is judged only when the run saw every class it applies to. A build with one project that checks classes sees them all. In a build whose projects check their own classes against one rules file, the classes that use an allow may be in another project, so only the allows that apply within the project's [module](#modules) alone are judged, such as those of a module's rules file; the root block and the packages outside the modules are not. |

The warnings do not fail the build. Gradle and Maven log them at the warn level, so they show as
`[WARNING]` in Maven and stay visible in a Gradle build run with `--warn`; the JSON report lists them
under `warnings`.

A file that does not compile prints the compiler's messages the same way, with the column and a caret;
a file that throws names the line; a build setting that does not fit the file, such as slices without
a `slice { }` block, says so under `problems in the build settings`.

## A declarative rules file

A rules file is a `byterails.kts` or a `byterails.dsl`. Both hold the same `byterails { }` block with
the same keywords, and the same text means the same rules in either.

| | `byterails.kts` | `byterails.dsl` |
| --- | --- | --- |
| What it is | A Kotlin script: dynamic. | A declaration: the calls and blocks of the DSL, and nothing else. |
| Programming | Values, loops, functions of your own, anything Kotlin has. | None. The file can only declare rules. |
| How it is loaded | Compiled and run by the Kotlin script host, and cached by content. | Read as it stands, without a compiler, by the parser of the language server. |
| Editor support | IntelliJ IDEA, through the script definition in `byterails-dsl`. | Any editor, through the language server of [flock-community/dsl-lang](https://github.com/flock-community/dsl-lang). |

```kotlin
// byterails.dsl
byterails {
    kotlin()

    pkg("com.acme.domain") {
        isolated()
        naming { endsWith("Service"); matches("[A-Z]\\w+Id") }
    }

    pkg("com.acme.infra.persistence") {
        allow("com.acme.domain")
        exclusive("org.jooq")
    }
}
```

A `.dsl` file holds calls, `name("text") { ... }`: a keyword, one string where the keyword takes one,
and a block of more calls where it takes one. Comments, `;` between two calls on a line, escapes, raw
strings between `"""`, named arguments such as `pkg(name = "com.acme")` and trailing commas are read
the way Kotlin reads them, so a valid `byterails.dsl` is a valid `byterails.kts` when it is renamed.
The other way round holds for a script that does not program. Every keyword of this document is
there: `allow`, `deny`, `exclusive`, `pkg`, `basePackage`, `exported`, `slice`, `naming` with
`endsWith`, `startsWith` and `matches`, `isolated`, `flat` and `allowAnything`. A base or default rule
set is applied by its id, `kotlin()` or `hexagonalSpring()`, which is the keyword the shipped sets
have in a script, and a rule set of your own on the classpath is applied the same way. In `slice { }`
that is a set of slice packages only, such as `hexagonal()`.

The file is parsed by [`community.flock.dsl:dsl-lang`](https://github.com/flock-community/dsl-lang#libraries),
the library of the language server below, so the build reads it exactly as the editor does and
reports the same syntax errors, every one of them in one run.

Anything else is Kotlin code and fails the build, with the line, the column and the way out:

```
byterails: /work/shop/byterails.dsl does not compile
  /work/shop/byterails.dsl:1:1: 'val' is Kotlin code, and a .dsl file holds calls with string arguments and blocks only; name the file byterails.kts to program in it
      val libraries = listOf("org.slf4j", "io.micrometer")
      ^
```

So does a call that is no keyword where it stands, every one of them in one run. The library checks
the file against the schema of byterails, the one the editor has, so the build refuses what the
editor marks, in the same words:

```
byterails: /work/shop/byterails.dsl does not compile
  /work/shop/byterails.dsl:3:5: unknown keyword 'alow'. Allowed here: allow, deny, pkg, basePackage, exported, slice, kotlin, java, hexagonal, hexagonalSpring
      alow("org.slf4j")
      ^
  /work/shop/byterails.dsl:4:5: 'exclusive' is not allowed in 'byterails'. Allowed here: allow, deny, pkg, basePackage, exported, slice, kotlin, java, hexagonal, hexagonalSpring
      exclusive("org.jooq")
      ^
```

What a keyword takes between its parentheses is in the schema as well, so the editor marks and
completes it. In the build byterails checks that itself, in the same run, since it knows what of it
is Kotlin code: `allow takes one string, as in allow("...")`.

What the rules themselves get wrong, a malformed prefix or an allow that can never apply, is reported
as for a script, and a violation names the file and the line the same way, `/work/shop/byterails.dsl:14`.

The kind of a file follows from its name: a rules file that ends in `.dsl` is declarative, any other
is a script. When the build names no rules file, the plugins take the `byterails.dsl` of a directory
when that is the one there and `byterails.kts` otherwise, for the root file and for the file of a
[module](#modules) alike, so one module can program its rules while the others declare them. A
directory with both fails the build, since nothing says which of them holds the rules.

The language server of [flock-community/dsl-lang](https://github.com/flock-community/dsl-lang) is made
for this syntax: it highlights the file, reports syntax errors while typing, and gives an outline
and folding of the `pkg` blocks. It comes as a VS Code extension, which claims every `.dsl` file,
and as a jar, a Node.js script and native executables that speak the language server protocol over
stdin and stdout, for IntelliJ IDEA with LSP4IJ, Neovim and any other editor with a client; its
README has the setup for each.

The server knows the syntax; the keywords it gets from a schema, and byterails brings its own. The
plugins write it where the server looks for it, so the project holds no schema and has nothing to
set up: a misspelt keyword, one in a block where it does not belong, or one with the wrong
arguments, is an error while typing, and the keywords that fit at the cursor are completed, each
with its arguments and a line on what it does.

| | The schema | Written |
| --- | --- | --- |
| Gradle | `build/dsl/byterails.json` | When the plugin is applied, so on every build and on the import of the build in an IDE, and by the `byterailsSchema` task, which `byterailsCheck` depends on. |
| Maven | `target/dsl/byterails.json` | By the `check` goal, and by the `schema` goal for a build that has not checked yet: `mvn byterails:schema`. |
| Command line | Where you say | `--schema <file>`, see [Command line and library](#command-line-and-library). |

Each project with the plugin gets the file in its own build directory, and the root of the build
gets it too, since that is where the root rules file is. The schema is that of the byterails version
of the build, and it is back with the next build after a `clean`. An IDE that imports a Maven build
does not run its goals, so there the schema comes with the first build.

The base and default rule sets are keywords of the schema as well. With Maven those are the sets
among the dependencies of the plugin, a set of your own included. The Gradle plugin writes the sets
that byterails ships, so a build with a rule set of its own adds that keyword in a schema of the
project: a copy of `build/dsl/byterails.json` as `.dsl/byterails.json` in the root, which the server
takes before the one of the plugin.

## Slices

An application cut into vertical slices, each with the same internal structure, describes that
structure once in the rules file and names the slices in the build:

```kotlin
// byterails.kts
byterails {
    allow("kotlin")
    allow("java.lang")
    allow("org.jetbrains.annotations")

    pkg("common")                   // shared code, relative to the base package

    slice {
        exported("api")             // every slice may use the api package of every other slice
        allow("org.slf4j")          // rules of each slice root, inherited by its packages

        pkg("api")
        pkg("domain")
        pkg("application") {
            allow("domain")
            allow("api")
        }
        pkg("infra") {
            allow("domain")
            exclusive("org.jooq")   // owned by the infra package of every slice, and by nothing else
        }
    }
}
```

```kotlin
// build.gradle.kts
byterails {
    basePackage.set("com.acme")
    slices.set(listOf("orders", "customers", "shipping"))
}
```

Maven takes the same as `<slices><slice>orders</slice>...</slices>` or `-Dbyterails.slices=orders,customers`.
Slice names are packages relative to the base package. The template expands into
`com.acme.orders`, `com.acme.orders.domain` and so on for each slice. The slice root is a declaration
of its own that covers the whole slice, so a class in a package of the slice the template does not
name gets the rules of the slice root. Next to `exported` and `pkg`, the block takes `allow`, `deny`,
`exclusive` and `naming` for the slice root, where an exclusive is owned by the roots of all slices
together. Template rules are relative to
the slice: `allow("domain")` in `orders` means `com.acme.orders.domain`, while a prefix that points
outside the template, such as `org.slf4j`, is taken as written. Slices cannot see each other, because
nothing allows them to, except through exported packages. An exclusive in the template is owned by
that package of every slice together, so the slices' copies never clash and the library stays denied
outside the slices. A rules file with a `slice { }` block and no configured slices fails to load, and
so does a build that names slices for a file without one, so the two sides cannot drift apart. The
exception is a build that also applies [default rules](#default-rules): they bring the slice template
with them, so the file needs no block of its own.

### Slices inside the layers

Some code bases put the technical layers first and the slices inside them: `com.acme.controllers.orders`
and `com.acme.repository.orders` rather than `com.acme.orders.controllers` and
`com.acme.orders.repository`. The same `slice { }` block describes them, and a build setting, the slice
pattern, says where the packages of a slice lie:

```kotlin
// build.gradle.kts
byterails {
    basePackage.set("com.acme")
    slices.set(listOf("orders", "customers", "shipping"))
    slicePattern.set("{pkg}.{slice}")
}
```

`{slice}` stands for each slice and `{pkg}` for each `pkg` of the `slice { }` block. Maven takes
`<slicePattern>{pkg}.{slice}</slicePattern>` or `-Dbyterails.slicePattern={pkg}.{slice}`, and the command
line `--slice-pattern '{pkg}.{slice}'`. The default is `{slice}.{pkg}`; these two are the patterns there
are. With `{pkg}.{slice}` the template of the previous section expands into `com.acme.api.orders`,
`com.acme.domain.orders`, `com.acme.application.orders` and `com.acme.infra.orders` for each slice, with
the slice after the whole name of the template package. What the rules mean does not change, so one
rules file serves either pattern:

| | `{slice}.{pkg}` | `{pkg}.{slice}` |
| --- | --- | --- |
| `pkg("domain")` in slice `orders` | `com.acme.orders.domain` | `com.acme.domain.orders` |
| `pkg("adapters.inbound")` | `com.acme.orders.adapters.inbound` | `com.acme.adapters.inbound.orders` |
| A sub-package the template does not name | `com.acme.orders.domain.model`, covered by `domain` | `com.acme.domain.orders.model`, covered by `domain` |
| Template rules, `allow("domain")` | `com.acme.orders.domain` | `com.acme.domain.orders` |
| A rule on a package with template packages beneath it, `deny("adapters")` | `com.acme.orders.adapters` | every package of the slice under it: `com.acme.adapters.inbound.orders`, `com.acme.adapters.outbound.orders`, and so on |
| `exported("api")` | `com.acme.orders.api` | `com.acme.api.orders`; it must name a package of the template |
| The slice root | the package `com.acme.orders`, which covers the whole slice | no package. Its rules, exclusives and naming reach every package of the slice, and a class in `com.acme.orders` is undeclared |
| Inheritance between template packages | down the package tree | as if they lay in one tree: `com.acme.adapters.inbound.controllers.orders` inherits from `com.acme.adapters.inbound.orders`, and an exclusive of the one reaches the other |

Every package of a slice lies in a package of the template, so with this pattern the template needs at
least one `pkg`, and a class of the slice in a layer the template does not name is undeclared. The layers
themselves, `com.acme.domain`, are not declared by the template. Declaring one at the top of the file,
`pkg("domain")`, declares the layer's own classes and passes its rules down to that layer of every slice;
its subtree does not let the slices in it reach each other. A violation's heading names the slice by
the base package and its name, `byterails: slice com.acme.orders`, as with the other pattern, and the
default rule sets apply unchanged: `hexagonalSpring` declares `com.acme.domain.model.orders`,
`com.acme.adapters.inbound.controllers.orders` and the rest of its layout for every slice.

## Modules

A build split into Gradle subprojects or Maven modules can make each of them a byterails module: a
package under the base package that the project's classes must live in, with a `byterails.kts` of its
own next to the build file. The root file keeps what every module shares, the module file adds what
lies under the module, and the build names the module:

```kotlin
// build.gradle.kts, the root project
plugins {
    id("community.flock.byterails")
}

byterails {
    basePackage.set("com.acme")     // inherited by every module project
}
```

```kotlin
// orders/build.gradle.kts
plugins {
    `java-library`                  // or Kotlin's plugin: the check reads the main classes
    id("community.flock.byterails")
}

byterails {
    module.set("orders")            // this project's classes live in com.acme.orders
}
```

```kotlin
// orders/byterails.kts
byterails {
    exported("api")                 // every other module may use com.acme.orders.api
    allow("org.slf4j")              // rules of the module root, inherited by the module's packages
    allow("common")                 // a package the root file declares

    pkg("api")
    pkg("domain") {
        allow("api")
        exclusive("org.jooq")       // owned across the build: no other module or package may use it
    }
}
```

| Concept | Meaning |
| --- | --- |
| `module` | A build setting: the project's classes belong to `com.acme.orders`, and no other project may put classes there. A project without one is checked against the root file alone, as before. |
| The module root | Declared implicitly and covers the whole subtree, like a slice root. The top-level `allow` and `deny` of the module file are its rules, inherited by the module's packages, with the root file's root block inherited underneath. |
| Declarations | `pkg("domain")` in the module file is `com.acme.orders.domain`. A rule prefix follows when it points into the module's declared packages, so `allow("api")` means `com.acme.orders.api`, while `allow("common")` is left for the base package to place. The root file may declare packages inside a module; a package both files declare has the rules of both. |
| `exported("api")` | Every other module may reference `com.acme.orders.api`. Nothing else crosses a module boundary unless the root file allows it, and a package the root file declares gets no export. |
| `slice { }` | The slices of a module are configured on the module's project and lie under the module: `com.acme.orders.eu`, `com.acme.orders.us`. With the `slicePattern` `{pkg}.{slice}` the layers lie under the module and the slices in them, `com.acme.orders.domain.eu`; a Gradle module project takes the root project's pattern unless it sets its own, and a Maven module the one its POM inherits. |
| `baseRules` | On the root project the base rules reach every package of the build, the modules included. On a module project they apply under the module. |
| `defaultRules` | On a module project the sets apply under the module: `hexagonal` declares `com.acme.orders.domain`, and a set that declares the base package, such as `hexagonalSpring`, describes the module root. |
| `WRONG MODULE` | A class compiled in the orders project whose package is not under `com.acme.orders`, or a class under `com.acme.orders` compiled by any other project. Nothing else is reported for such a class, because it would be judged by the wrong rules. |

Every project's check loads the root file and the rules file of every module, so an exclusive claimed
in one module is enforced in all of them, a cycle between modules is found, and the exports are known
everywhere. Which modules exist is read from the build: in Gradle every project that applies the plugin
and sets `module`, in Maven every module of the reactor whose POM configures `<module>` on this plugin,
so a `-pl` selection still sees all of them. A module without a rules file has the root rules and its
base and default rules only; `moduleRulesFile` points the module at a file elsewhere. A `byterails.kts` next to
a build file that sets no module name fails the build, so a module cannot silently lose its rules. On a module project, `slices`, `slicePattern`, `baseRules` and `defaultRules` belong to the
module; the root project's own settings go with the root file, which may be absent once there are
modules. `basePackage { }` is not allowed in a module file, since the module root is declared implicitly.
A violation names a rules file by its full path, `/work/shop/orders/byterails.kts:7`, so it is clear which file is meant. Modules are a
feature of the two plugins; the command line checks against one rules file.

```
byterails: package com.acme.shared: 1 violation
  WRONG MODULE is compiled in module "customers" but lies outside its package com.acme.customers
    fix      move the classes under com.acme.customers, or into the project of the module that owns them
    Misplaced.java:1  Misplaced
```

Maven takes the module in the plugin configuration of the module's POM:

```xml
<!-- orders/pom.xml -->
<plugin>
  <groupId>community.flock.byterails</groupId>
  <artifactId>byterails-maven-plugin</artifactId>
  <configuration>
    <module>orders</module>
  </configuration>
</plugin>
```

Maven merges a parent's plugin configuration into every module, so `<basePackage>` in the parent POM
reaches all of them, as intended, but so would `<slices>`, `<baseRules>` or `<defaultRules>` meant for one module;
keep those in the module's POM. The goal reads the other modules from the reactor, so run it from the
multi-module root.

## Base rules

Base rules are what a language gives every class: the standard library. They are rule sets you apply
by name, and they apply to everything. A base rule set holds root allows only, and unlike the root
block of a rules file those allows also reach a package marked `isolated()`, because no class can
exist without them. That is the difference with [default rules](#default-rules), which are templates
for an architecture and are inherited like the rules of a rules file.

| Id | What it allows |
| --- | --- |
| `java` | The Java standard library: the whole `java` namespace, the `javax` and `com.sun` packages JDK 21 itself exports, the `jdk` namespace, `netscape.javascript`, and the W3C DOM, SAX and JGSS packages. Not `javax` as a whole, because `javax.persistence`, `javax.inject` and friends are libraries, not the JDK. It is the grant every Java project needs, so the rules file only has to say what is specific to the application. |
| `kotlin` | The Kotlin standard library: `kotlin`, the `org.jetbrains.annotations` the compiler writes into every class, and everything the `java` set allows, because Kotlin's collections, strings and boxed numbers compile to `java.util` and `java.lang`. A Kotlin project needs no other root allows. |

Apply them with `baseRules` in the build, `--base-rules` on the command line, or the keywords
`java()` and `kotlin()` at the top of a rules file:

```kotlin
// build.gradle.kts
byterails {
    baseRules.set(listOf("kotlin"))
}
```

```xml
<!-- pom.xml -->
<baseRules>
  <baseRule>java</baseRule>
</baseRules>
```

Base rules are broad grants, so narrowing one is expected: a `deny("javax.swing")` at the root or an
`exclusive("javax.sql")` in the persistence package wins over the `java` allows, and the validator
never reports a rule-set allow as dead. A deny in the root block does not reach an isolated package,
so narrow the base rules there with a deny in the package itself. An allow the rules file repeats,
such as `allow("kotlin")` next to the `kotlin` base rules, is harmless.

With a base rule set alone the rules file may be absent. A base rule set of your own extends
`BaseRuleSet` and declares root rules only; it is registered like a default rule set, as described
below. Naming a default rule set in `baseRules`, or a base rule set in `defaultRules`, is a
configuration error that says which setting the name belongs in.

## Default rules

Default rules are templates: rule sets that declare the packages of an architecture, which you apply
by name. A default rule set expands into ordinary package
declarations, so everything above about inheritance, matching and reporting applies to it unchanged.
It can be applied from the build alone, with no `byterails.kts` at all, or on top of a rules file.

The rule sets live in the `byterails-rules` module and are written with the same DSL as a rules
file: one file per set in the package `community.flock.byterails.rules`, so what a set declares
is read the way a `byterails.kts` is read. This is the whole of `hexagonal`:

```kotlin
object Hexagonal : DefaultRuleSet(
    id = "hexagonal",
    description = "a domain package without external dependencies, in every slice",
    allowsLabel = "the language baseline: ${LANGUAGE_BASELINE.joinToString(", ")}",
) {
    override fun ByterailsBuilder.rules() {
        slice {
            pkg("domain") {
                isolated()
                LANGUAGE_BASELINE.forEach { allow(it) }
            }
        }
    }
}
```

Top-level declarations of a set are relative to the base package, and its `slice { }` block holds
what every slice gets: with slices configured it joins the slice template, without it goes under the
base package. The `slice { }` block of a set declares packages only, because without slices there is
no slice root to hold anything else. The core finds the sets through a service-loader provider, so a
rule set of your own, base or default, is a class like the one above, listed by a `RuleSetProvider` that is
registered in `META-INF/services/community.flock.byterails.rules.RuleSetProvider`, in a jar on
the tool classpath: `byterails { toolClasspath.from(...) }` in Gradle, a dependency of the plugin in
Maven.

### The rule sets

| Id | What it declares | What it catches |
| --- | --- | --- |
| `hexagonal` | A `domain` package that cannot have any external dependency. With slices configured, one in every slice; without, one under the base package. The package is *isolated*: it inherits nothing from the root block or an enclosing declaration, and may reference only the language baseline and its own subtree, plus what the [base rules](#base-rules) allow. | Any class in `domain` that touches a framework, a library, an adapter or another package of the application, whatever the rest of the rules file allows. |
| `hexagonalSpring` | The hexagonal layout of a vertically sliced Spring Boot service: the application class and a `config` package under the base package, and in every slice an isolated `domain` split into `model`, `ports` and `services`, an `application` layer, and `adapters.inbound` and `adapters.outbound` with fixed places for controllers and database code. See [The hexagonalSpring layout](#the-hexagonalspring-layout). | A package outside the layout, a dependency pointing outwards, a `@Configuration` outside `config`, a Spring web annotation outside `controllers`, a controller using more of Spring than HTTP needs, persistence code outside `adapters.outbound.database`, a misnamed port, service or configuration class. |

The language baseline is what a class needs to exist plus the value types a domain model is made of:
`kotlin`, `org.jetbrains.annotations`, `java.lang`, `java.util`, `java.time`, `java.math` and
`java.text`. Nothing in it talks to the outside world. It is what the domain may use when no base
rules are applied; with `java` or `kotlin` as base rules the domain may use the whole standard library.

A violation reads like any other, except that allows coming from a rule set show as one token, the
`declared` row names the set, and the run ends with a legend that spells the token out. Here
`com.acme.sales.domain.Leak` holds a `java.net.URI` and no base rules are applied; with `java` or
`kotlin` as base rules the domain may use the whole standard library and this passes:

```
byterails: slice com.acme.sales: 1 violation in 1 package

byterails: package com.acme.sales.domain: 1 violation
  declared pkg("com.acme.sales.domain") from the hexagonal rule set, isolated
  may use  [hexagonal]
  NOT ALLOWED  uses java.net, which no rule allows
    fix      add pkg("domain") { allow("java.net") } to slice { }
    Leak.java:3  import java.net.URI

byterails: [hexagonal] stands for the language baseline: kotlin, org.jetbrains.annotations, java.lang, java.util, java.time, java.math, java.text
```

### The hexagonalSpring layout

`hexagonalSpring` is the whitelist form of a layout in common use for Spring Boot services. It needs a base package and is meant for a sliced service; without slices the slice
part goes under the base package. With the [slice pattern](#slices-inside-the-layers) `{pkg}.{slice}` every `<slice>.x` below
is `x.<slice>`, `com.acme.domain.model.orders`, with the same rules. Under `com.acme` with slices `orders` and `customers` it declares:

| Package | May reference | Named |
| --- | --- | --- |
| `com.acme` (flat) | anything the root block does not deny and no other package owns | `*Application` |
| `com.acme.config` | anything, as above; owns `org.springframework.context.annotation.Configuration` | `*Config` |
| `<slice>.domain.model` (flat, isolated) | `kotlin`, `org.jetbrains.annotations`, the `java` namespace, `org.springframework.stereotype` | |
| `<slice>.domain.ports` (flat, isolated) | the same plus `domain.model` | `*Port` |
| `<slice>.domain.services` (flat, isolated) | the same plus `domain.model` and `domain.ports` | `*Service` |
| `<slice>.application` | `domain.*`, `org.springframework.stereotype`; denies `adapters.outbound` | |
| `<slice>.adapters.inbound` | `domain.model`, `domain.services`, `application`; denies `domain.ports` and `adapters.outbound` | |
| `<slice>.adapters.inbound.controllers` | plus `org.springframework.http`, `.security.access.prepost`, `.validation.annotation`, `.web.multipart`; owns `org.springframework.web.bind.annotation` | |
| `<slice>.adapters.inbound.controllers.error` | plus `org.springframework.dao`, `.security.access`, `.stereotype`, `.validation`, `.web` | |
| `<slice>.adapters.outbound` | `domain.model`, `domain.ports`, `org.springframework.stereotype`; denies `domain.services` and `adapters.inbound` | |
| `<slice>.adapters.outbound.database` (flat) | what `adapters.outbound` may, plus the persistence libraries and its `model` and `mappers` | |
| `<slice>.adapters.outbound.database.mappers` (flat) | what `adapters.outbound` may, plus `database.model` | |
| `<slice>.adapters.outbound.database.model` (flat) | what `adapters.outbound` may, plus the persistence libraries | |

A row that says "plus" adds to the row of the enclosing package, which it inherits. The persistence
libraries are `org.springframework.data`, `jakarta.persistence`, `javax.persistence`, `org.jooq`,
`com.mongodb`, `io.r2dbc` and `org.jetbrains.exposed`.

A naming rule tests a Kotlin file class without its `Kt` suffix, so `OrderPort.kt` with
top-level functions passes `endsWith("Port")` as `OrderPortKt`. Everything except the domain inherits the root block
and the slice root, which is how a rules file widens the layout: `allow("org.slf4j")` in `slice { }`
reaches every adapter, and a sub-package declaration such as `pkg("adapters.inbound.kafka") {
allow("org.springframework.kafka") }` gives one adapter what only it needs. The domain is isolated
and flat, so nothing it inherits can widen it. What the domain needs on top, a logging library or the
model of a shared kernel, the rules file adds by declaring the package too, see
[Adding to a rule set](#adding-to-a-rule-set). The slice root is declared as always, so a class directly in `<slice>` or `<slice>.domain`
is not undeclared; it gets the slice root's rules, which allow nothing of the domain.

What source-level guardrails for this layout usually check and this rule set does not: rules conditioned on annotations, supertypes
or function names (`@RestController` classes ending with `Controller`, outbound `*Adapter` classes
implementing a port, `toDomain` mappers living in `mappers`), a `@RequestBody` parameter that is a
domain type, the Kafka listener and sender conventions, integration-test conventions, and inline
fully qualified names. Those are source-level or member-level rules; see the PRD for what is planned.

```kotlin
// build.gradle.kts: the layout from the build alone
byterails {
    basePackage.set("com.acme")
    slices.set(listOf("orders", "customers"))
    baseRules.set(listOf("kotlin"))
    defaultRules.set(listOf("hexagonalSpring"))
}
```

### Gradle

The plugin's `defaultRules` list names the default rule sets and `baseRules` the base ones. Together
with `basePackage` and `slices` this is a complete configuration; no rules file is needed:

```kotlin
// build.gradle.kts
plugins {
    kotlin("jvm") version "2.3.21"
    id("community.flock.byterails") version "0.1.0"
}

byterails {
    basePackage.set("com.acme")
    slices.set(listOf("orders", "customers", "shipping"))
    baseRules.set(listOf("kotlin"))
    defaultRules.set(listOf("hexagonal"))
}
```

`kotlin` allows the standard libraries in every package, the isolated domain included, and `hexagonal` declares
`com.acme.orders.domain`, `com.acme.customers.domain` and `com.acme.shipping.domain`, each isolated.
Every other package of the application is undeclared and reported as such until the rules file lists
it, which is the whitelist doing its job. Without `slices` the same configuration declares one
`com.acme.domain`. A Java project uses `java` as its base rules instead of `kotlin`. `./gradlew byterailsCheck` runs the
check, and `check` depends on it. In a violation of a package that a rule set declared,
the `fix` row names the declaration to add to the rules file, `add pkg("domain") { allow("java.net") } to slice { }`,
or the one to add the rule to when the file declares the package already.

With a rules file present, the base and default rules are added to it. The file describes the rest of the
structure and the rule sets supply the standard-library allows and the domain:

```kotlin
// byterails.kts
byterails {
    slice {
        exported("api")
        pkg("api")
        pkg("application") {
            allow("domain")
            allow("api")
        }
        pkg("infra") {
            allow("domain")
            exclusive("org.jooq")
        }
    }
}
```

Declaring `domain` in the file as well adds to the package of the rule set, as the next section describes.

### Adding to a rule set

A rule set is a default, and a project adds to it in the rules file with the words it already has.
A package declared more than once is one declaration, and a prefix that more than one package claims
with `exclusive` is owned by those packages together:

```kotlin
// byterails.kts
byterails {
    kotlin()
    hexagonalSpring()

    // Handler interfaces generated from an API contract, with the mapping annotations on them.
    pkg("api") {
        allowAnything()
        exclusive("org.springframework.web.bind.annotation")
    }

    slice {
        pkg("domain.model") { allow("common.domain.model") }    // a shared kernel
        pkg("domain.ports") { allow("common.domain.model") }
    }
}
```

| Concept | Meaning |
| --- | --- |
| A package declared more than once | One declaration with the `allow`, `deny` and `exclusive` rules of all of them: a rule set's and the file's, two in one file, the root file's and a module file's. |
| `isolated()` and `flat()` | Hold when one of the declarations says so. The file cannot lift them from a package of a rule set, so `domain.model` above still inherits nothing; the allow in its own block is what reaches it. |
| `naming { }` | One block per package. A second one is an error at load time, also when the first comes from a rule set. |
| An exclusive claimed more than once | Exclusive to the packages that claim it. Above, the web annotations belong to the controllers of every slice and to `api`, and to nothing else. The claims must name the same prefix; overlapping prefixes still clash. |

The output names every place. A package the file declares next to a rule set reads
`declared pkg("com.acme.orders.domain.ports") from the hexagonalSpring rule set, isolated, and at /work/shop/byterails.kts:14`,
and a shared exclusive reads
`rule     exclusive("org.springframework.web.bind.annotation") from the hexagonalSpring rule set, and in pkg("com.acme.api") at /work/shop/byterails.kts:8`.
In the JSON report these are `alsoAt` on the declaration and `sharedWith` on the rule.

Because declaring a package again is no error, a misspelled name declares a new package and its rules
never reach the one that was meant. A package the file declares that holds no class and whose name is
one edit away from another declared package is therefore a warning:

```
byterails: warning: /work/shop/byterails.kts:14: pkg("domain.modle") declares com.acme.orders.domain.modle, which has no classes and is one edit away from pkg("com.acme.orders.domain.model") from the hexagonalSpring rule set, isolated; if that package was meant, correct the name, because the rules of this block do not reach it
```

### Maven

The `check` goal takes the same settings. `baseRules` and `defaultRules` are lists, so each entry is
its own element:

```xml
<plugin>
  <groupId>community.flock.byterails</groupId>
  <artifactId>byterails-maven-plugin</artifactId>
  <version>0.1.0</version>
  <configuration>
    <basePackage>com.acme</basePackage>
    <slices>
      <slice>orders</slice>
      <slice>customers</slice>
      <slice>shipping</slice>
    </slices>
    <baseRules>
      <baseRule>java</baseRule>
    </baseRules>
    <defaultRules>
      <defaultRule>hexagonal</defaultRule>
    </defaultRules>
  </configuration>
  <executions>
    <execution>
      <goals>
        <goal>check</goal>
      </goals>
    </execution>
  </executions>
</plugin>
```

Every setting is also a property, so a one-off run needs no POM change:

```
mvn verify -Dbyterails.basePackage=com.acme -Dbyterails.slices=orders,customers -Dbyterails.baseRules=java -Dbyterails.defaultRules=hexagonal
```

When the multi-module root holds a `byterails.kts`, the base and default rules are added to it, exactly as in
Gradle; when it does not, they stand alone. A rules file that is absent while no base or default
rules are set fails the build with a message naming the expected path.

### In the rules file and by hand

The same rule sets are available as calls in the rules file, for teams that keep everything in one
place: `java()`, `kotlin()`, `hexagonal()` and `hexagonalSpring()` at the top level, and `hexagonal()`
inside `slice { }` as well. A set's slice part goes into the file's `slice { }` block when there is
one and under the base package otherwise, wherever in the file the call is. Any rule set built with
the DSL can be applied the same way with `include(ruleSet)`. The building blocks behind the sets are
available on any package:

```kotlin
pkg("domain") {
    isolated()          // inherit nothing but the base rules, not even the root block
    allow("kotlin")     // then list exactly what this package may use
    allow("java.lang")
}

pkg("domain.model") {
    flat()              // this package only; domain.model.money would be undeclared
}
```

The CLI takes `--base-rules kotlin --default-rules hexagonal`. Naming a rule set that does not exist is a
configuration error that lists the known ids and suggests the nearest one; naming one twice is folded
into one. From compiled
code the keywords are extension functions in `community.flock.byterails.rules`, so a test that
builds rules with `byterails { kotlin(); hexagonal() }` imports them from there.

## Gradle

```kotlin
plugins {
    kotlin("jvm") version "2.3.21"
    id("community.flock.byterails") version "0.1.0"
}
```

The plugin adds a `byterailsCheck` task that reads the classes of the project's `main` source set
against `byterails.kts` or `byterails.dsl` in the root project. The classes and the dependency of `check` on the task come
with the `java` plugin or one built on it, such as Kotlin's, so apply the plugin to projects that
compile JVM code. Every project of a multi-module build checks its own classes against the same file,
plus the rules files of the [modules](#modules) when the build has them. Violations fail the task and
are written to `build/reports/byterails/violations.json`. The task is cacheable and up to date until
the classes, a rules file or a setting changes.

| Setting in `byterails { }` | Meaning | Default |
| --- | --- | --- |
| `rulesFile` | The rules file. It may be absent when `baseRules` or `defaultRules` is set or the build has modules; otherwise a missing file fails the task. A file that ends in `.dsl` is [declarative](#a-declarative-rules-file). | `byterails.kts` in the root project, or `byterails.dsl` when that is the one there |
| `basePackage` | The package every name in the rules file is relative to. A subproject inherits the root project's value when the root project applies the plugin. | unset: every name is absolute |
| `slices` | The [slices](#slices), relative to the base package. | none |
| `slicePattern` | Where the packages of a slice lie: `{slice}.{pkg}`, `com.acme.orders.domain`, or `{pkg}.{slice}`, `com.acme.domain.orders`; see [Slices inside the layers](#slices-inside-the-layers). A subproject inherits the root project's value. | `{slice}.{pkg}` |
| `baseRules` | Ids of the [base rule sets](#base-rules) to apply: `java` or `kotlin`. | none |
| `defaultRules` | Ids of the [default rule sets](#default-rules) to apply. | none |
| `module` | The [module](#modules) this project is. | unset |
| `moduleRulesFile` | The rules file of this project's module; ignored without `module`. | `byterails.kts` or `byterails.dsl` in the project directory |
| `reportOnly` | Print the violations and keep the build green. | `-Pbyterails.reportOnly`, else `false` |
| `verbose` | Print every reference and the rules in effect. | `-Pbyterails.verbose`, else `false` |
| `toolClasspath` | The byterails core and rule sets the task runs. | the `byterails` configuration: `byterails-core` and `byterails-rules` in the plugin's version |

### Reading a violation

The output follows where a violation comes from: a heading per slice, under it a heading per package,
and under that one block per cause. The package heading says once what its blocks share: the block of
the rules file that declares the package, with its line, and what the package may use. A block is a
sentence about the package, a `fix` row naming the change to the rules file that would settle it (moving the code is always the other way out, so it is not repeated), and one line per violation that
starts with the source file and line. Violations with the same cause, that is the same package, kind,
referenced package and deciding rule, form one block, because they are one line to change in the rules
file or one piece of code to move. Undeclared packages are one table for the run.

A violation is an import, not a use: one import statement that brings in a type the package may not
use, or one line that writes such a type out in full, package and all. How often the class uses the
type, and in which members, does not change it: the classes compiled from one source file, its lambdas,
anonymous and nested classes among them, share the imports of the file, so the import is one violation
for all of them. A wildcard import is one violation for every type it brings in that the package may
not use, and an import of a class covers its nested classes. A type the source names neither way,
because it is inferred, inherited, or comes in with an inline function or a Kotlin top-level function
of another package, stands at the first line that uses it, `OrderService uses org.acme.Clock without an
import`. Byterails still finds the references in the class files, so an import the compiled code does
not use, or one that only brings in a constant the compiler copies, is not a violation. A class reported
as a whole, undeclared or in the wrong module, stands at its package statement, and a misnamed class at
its declaration.

```
byterails: package com.acme.domain: 3 violations
  declared pkg("com.acme.domain") at /work/shop/byterails.kts:12
  may use  java.lang, java.time, java.util, kotlin, org.jetbrains.annotations
  NOT ALLOWED  uses org.springframework.web.client, which no rule allows
    fix      add allow("org.springframework.web.client") to pkg("domain")
    /work/shop/src/main/kotlin/com/acme/domain/OrderService.kt:5  import org.springframework.web.client.RestTemplate
    /work/shop/src/main/kotlin/com/acme/domain/Shipping.kt:3      import org.springframework.web.client.*
  DENIED       uses jakarta.persistence, which deny("jakarta.persistence") forbids
    rule     deny("jakarta.persistence") in pkg("com.acme.domain") at /work/shop/byterails.kts:14
    fix      lift the deny
    /work/shop/src/main/kotlin/com/acme/domain/Order.kt:18  jakarta.persistence.EntityManager written out in full

byterails: 3 violations in 2 groups, 1,204 classes, 17 packages
```

Every file is named by its full path, the rules file, the source files and the report, and a source
file with the line of the violation, so a console or an IDE turns each into a link to the import. The
plugins find a source file under the source directories of the build; the command line takes them with
`--sources`. Without them the source files are not read: a file is named by its file name, and a
violation stands at the first line of the class file that uses the type, `OrderService.kt:42  OrderService
uses org.springframework.web.client.RestTemplate`, one per type and source file.

With a base package, a `fix` row writes a package the way the rules
file does, relative to the base package: `pkg("domain")` and `allow("infra.web")`, not the fully
qualified name. A package outside the base package keeps its full name.

With [slices](#slices) configured, the packages of a slice follow a line that names the slice and
counts what is under it, and the packages outside the slices come first under `outside the slices`:

```
byterails: slice com.acme.orders: 7 violations in 2 packages

byterails: package com.acme.orders.domain: 5 violations
  ...
```

The kinds: `UNDECLARED` for a class in a package no declaration covers, `WRONG MODULE` for a class
compiled in the wrong [module](#modules), `NOT ALLOWED` when no rule allows the referenced package,
`DENIED` when a deny forbids it, `EXCLUSIVE` when another package owns it, and `NAMING` for a class
name that matches no pattern. `may use` lists the allows in effect for the package, its own and the
inherited ones; the package's own subtree is always allowed and is not listed. A `hint` row follows the
fix when the reference is one every compiler emits, `kotlin`, `java.lang` or
`org.jetbrains.annotations`.

A build without [base rules](#base-rules) and without root allows for the language has such a
reference in every class. When there are twenty or more uses of `java`, `kotlin` or
`org.jetbrains.annotations` that no rule allows, in at least half of the source files that have rules, the
console leaves them out and one warning stands in for them. They still count, and still fail the build:

```
byterails: warning: 1834 violations in 212 files are not listed: they use the Kotlin and Java standard libraries, which no rule allows. Apply the kotlin base rules, baseRules "kotlin" in the build or kotlin() in the rules file, or allow the packages in the root block; the JSON report and the verbose output list every one
byterails: 1,837 violations (1,834 not listed) in 2 groups, 212 classes, 17 packages, 1 warning
```

The undeclared packages of a run come first, as one table with the number of classes and the source
files of each package, and a note when a flat declaration sits just above it:

```
byterails: UNDECLARED   2 packages are not declared
  fix      declare each with pkg("...") in the rules file, or move its classes into a declared package; only declared packages may exist
  com.acme.billing        3 classes  Invoice.kt:1, InvoiceLine.kt:1, Tax.kt:1
  com.acme.infra.web.dto  1 class    OrderDto.kt:1   under flat pkg("com.acme.infra.web") at byterails.kts:31, which covers no sub-packages
```

The summary counts one violation per import and per line that writes a type out in full, and per
class for the kinds that report a class as a whole. A block shows at most ten lines and the undeclared
table at most twenty packages; what was left out is announced with the switch that prints it. The JSON
report under `build/reports/byterails/violations.json` (schema 3) holds every violation with its
`sourceFile` and `line`, and under `source` what stands on that line: its `form`, `import`,
`qualified`, `use`, `class_file`, `class` or `package`, and its `text`, the import statement or the name
as written. Every class file reference the violation stands for is under `sites`, with the `class` that
holds it, the `target` type, the member and the line the class file records; `targets` lists the types
when a wildcard brings in more than one. Each entry has the `slice` it lies in and `"unlisted": true`
when the console left it out, next to the counts and the warnings. The verbose output prints the same,
every site on a line of its own. `-Pbyterails.verbose=true`, or `byterails { verbose.set(true) }`, prints the settings
of the run, every reference on a line of its own with the fully qualified names and the JVM descriptor
as they stand in the class file, and the rules in effect for every package that has a violation. The
same lines are logged at Gradle's info level, so `--info` shows them too. When the violations fail
the build they are logged at the error level, in Gradle and in Maven, so what broke the build stands
with the failure whatever the log level; a clean or report-only run logs at the usual level. Warnings,
such as an [allow that no class uses](#rules-without-effect), are logged at the warn level. A failing
task ends with the count and both places: `byterails: 3 violations, listed above; every reference is in
/work/shop/build/reports/byterails/violations.json and in the output of -Pbyterails.verbose=true`.

A project whose packages all live under one root can set `byterails { basePackage.set("com.acme") }`
and write the rules file relative to it: `pkg("domain")` then means `com.acme.domain`. A rule prefix
is prefixed too when it points into the declared package tree, so `allow("domain")` becomes
`allow("com.acme.domain")` while `allow("kotlin")` stays as written.

While adopting byterails on an existing code base, `-Pbyterails.reportOnly=true` prints every
violation and keeps the build green. The same switch is available as `byterails { reportOnly.set(true) }`.
The tool runs in a class loader of its own, so neither Gradle's nor the build's Kotlin version
matters; `byterails { toolClasspath.setFrom(...) }` overrides where the core comes from. A
configuration error fails the task with the message alone; anything else is reported as an internal
error, with the stack trace under `--stacktrace` or the verbose switch.

## Maven

```xml
<plugin>
  <groupId>community.flock.byterails</groupId>
  <artifactId>byterails-maven-plugin</artifactId>
  <version>0.1.0</version>
  <configuration>
    <basePackage>com.acme</basePackage>
  </configuration>
  <executions>
    <execution>
      <goals>
        <goal>check</goal>
      </goals>
    </execution>
  </executions>
</plugin>
```

The `check` goal runs in the `verify` phase and reads the module's compiled classes, the build output
directory, against `byterails.kts` or `byterails.dsl` in the multi-module root directory. Each module checks its own
classes, violations fail the build, and the JSON report lands in `target/byterails/violations.json`.
A module with `pom` packaging or without compiled classes is passed over.

The goal also writes `target/dsl/byterails.json`, the schema with which an editor checks and completes
a [`byterails.dsl`](#a-declarative-rules-file). The `schema` goal writes that file and checks
nothing; it is bound to `initialize` when it is among the goals of the execution.

| Parameter | Property | Default |
| --- | --- | --- |
| `<rulesFile>` | `byterails.rulesFile` | `byterails.kts` in the multi-module root directory, or `byterails.dsl` when that is the one there |
| `<basePackage>` | `byterails.basePackage` | unset: every name is absolute |
| `<slices>` | `byterails.slices`, comma-separated | none |
| `<slicePattern>` | `byterails.slicePattern` | `{slice}.{pkg}` |
| `<baseRules>` | `byterails.baseRules`, comma-separated | none |
| `<defaultRules>` | `byterails.defaultRules`, comma-separated | none |
| `<module>` | `byterails.module` | unset |
| `<moduleRulesFile>` | `byterails.moduleRulesFile` | `byterails.kts` or `byterails.dsl` in the module's directory |
| `<reportOnly>` | `byterails.reportOnly` | `false` |
| `<verbose>` | `byterails.verbose` | `false` |
| `<skip>` | `byterails.skip` | `false` |
| `<reportFile>` | | `target/byterails/violations.json` |
| `<scriptCacheDir>` | | `target/byterails/script-cache` |

`<verbose>true</verbose>` or `-Dbyterails.verbose=true` prints every reference and the rules in effect
as the Gradle plugin's verbose does; the same lines are logged at the debug level, so `-X` shows them
too. A Maven module that configures
`<module>` is a byterails [module](#modules); the goal finds the other modules' rules files through
the reactor. The same rules file gives the same result from Gradle and Maven, because both call the
same core.

## Command line and library

The core ships a small CLI. Its exit status is 0 for a clean run, 1 on violations and 2 when the check
could not run, for a usage error, a configuration error or an internal error:

```
java -cp <byterails-core, byterails-rules and their dependencies> community.flock.byterails.cli.Main \
    --rules byterails.kts --classes build/classes/kotlin/main:build/classes/java/main \
    --report build/byterails.json --report-only --verbose
```

| Option | Meaning |
| --- | --- |
| `--rules <file>` | The rules file. Required unless `--base-rules` or `--default-rules` is given. |
| `--classes <dir>[:<dir>...]` | The class directories, separated by the platform's path separator; the option may be repeated. Required. |
| `--sources <dir>[:<dir>...]` | The source directories of the classes; with them a violation names its source file by full path and stands at the import, or the line that writes the type out in full. The option may be repeated. |
| `--base-package <package>` | The package the rules file is relative to. |
| `--slices <a,b>` | The slices the `slice { }` block applies to. |
| `--slice-pattern <pattern>` | Where the packages of a slice lie: `{slice}.{pkg}`, the default, or `{pkg}.{slice}`. |
| `--base-rules <a,b>` | Ids of the base rule sets to apply. |
| `--default-rules <a,b>` | Ids of the default rule sets to apply. |
| `--report <file>` | Where to write the JSON report; without it none is written. |
| `--cache <dir>` | Where compiled rules files are kept, by content hash, so an unchanged file is not compiled again. |
| `--report-only` | Print the violations and exit with 0. |
| `--partial` | The classes are part of those checked against the rules file, as when each module of a build is checked on its own; only the allows that apply within the module are then reported when [no class uses them](#rules-without-effect). |
| `--verbose`, `-v` | Print every reference and the rules in effect, and the stack trace behind an error. |
| `--schema <file>` | Write the [schema of `byterails.dsl`](#a-declarative-rules-file) for the language server to that file, and check nothing. |
| `--help`, `-h` | Print the usage. |

The same rules can be built in code with the DSL and checked from a test:

```kotlin
val rules = byterails { allow("kotlin"); allow("java.lang"); pkg("com.acme") }
val result = Byterails.check(rules, listOf(File("build/classes/kotlin/main")))
assertTrue(result.isClean, result.violations.joinToString("\n") { it.message })
```

`byterails { }` throws a `ConfigException` for what is wrong in the rules as written, and
`Byterails.check` for what the validator finds. A rule set written relative to a base package or with
a `slice { }` block is resolved first, in this order, with the extension functions of
`community.flock.byterails.model`: `rules.withSlices(listOf("orders")).withBasePackage("com.acme")`, or `withSlices(listOf("orders"), SlicePattern.PKG_SLICE)`
for [the slices inside the layers](#slices-inside-the-layers).
`Byterails.check` reports an [allow that no class uses](#rules-without-effect) among the result's
`warnings`; pass `allClasses = false` when other class directories are checked against the same rules
on their own.
`Byterails.load(File("byterails.kts"), basePackage = "com.acme")` reads a rules file the way the
plugins do and returns the rule set with its warnings.

## What byterails reads

A reference is any class name the compiler wrote into the class file: superclasses and interfaces,
generic signatures, annotations and their arguments, field and method descriptors, every instruction
in a method body, class literals, invokedynamic call sites with their bootstrap arguments, local
variable tables, exception handlers, record components and permitted subclasses. Nested classes are
checked as classes of their own, so lambda and coroutine bodies are covered. Every `.class` file under
the class directories is read except `module-info.class`. A class file written for a JDK newer than
the release of byterails knows stops the check with a message that names the JDK.

## What it cannot see

- **Inlined constants.** A Kotlin `const val` or a Java `static final` primitive or String is copied
  into the user at compile time and leaves no reference.
- **Inline functions.** The body of a Kotlin `inline fun` is copied into every caller, so the caller
  carries the references of the inlined body and the violation appears there.
- **Strings and reflection.** `Class.forName`, component scanning by package name and serialization
  type ids are invisible.
- **Type aliases, source-retention annotations, value classes.** Erased before bytecode.
- **Multiplatform.** Only JVM targets produce class files.
- **Members.** Rules see types, not members. Banning a class bans every use of it.

## Design

The product requirements, the rule model with its evaluation order, the decisions log and the open
questions are in [docs/PRD.md](docs/PRD.md).

## Building

```
./gradlew build
./gradlew publishToMavenLocal && mvn -f byterails-maven-plugin/pom.xml verify
```

The Gradle build compiles a corpus of Kotlin and Java fixtures and asserts where every kind of
reference is found, runs the Gradle plugin against real builds with TestKit, and checks
`byterails-dsl`, `byterails-core` and `byterails-rules` against this repository's own [`byterails.kts`](byterails.kts)
with the task `byterailsSelfCheck`. The Maven plugin is
built by Maven, because its descriptor comes from Maven's plugin tooling, and runs its integration
tests against sample projects with the invoker plugin.

## Releasing

Publishing a GitHub release runs the deploy workflow, which builds, tests and publishes the DSL, the
core, the rules, the Gradle plugin and the Maven plugin to Maven Central under the release tag, with a leading `v`
dropped. Every push to `main` publishes the `-SNAPSHOT` version from `gradle.properties` to the
Central snapshot repository, and the workflow can be dispatched by hand with a version. It needs four
repository secrets: `SONATYPE_USERNAME` and `SONATYPE_PASSWORD`, a Central Portal user token, and
`GPG_PRIVATE_KEY` and `GPG_PASSPHRASE` for signing. The Gradle side uses the Nexus publish plugin
against the Central Portal's staging API; the Maven side uses the Central publishing plugin with the
`release` profile. Both sign with the same key.

## Status

0.1: core library, `byterails.kts` and `byterails.dsl` loaders, Gradle plugin, Maven plugin, CLI, slices, default rules,
modules, verbose output. Planned next:
kind-aware and annotation-conditioned naming, expiring allows, SARIF and JUnit XML reports.
