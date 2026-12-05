package community.flock.byterails.script

import community.flock.byterails.declarative.DeclarativeRules
import community.flock.byterails.model.ConfigException
import community.flock.byterails.model.ConfigPhase
import community.flock.byterails.model.RuleSet
import java.io.File

/**
 * Loads a rules file of either kind into a [RuleSet]. A file that ends in `.dsl` is declarative and
 * is read as it stands, see [DeclarativeRules]; any other file is a Kotlin script, which
 * [ScriptLoader] compiles and runs. Both hold the same `byterails { }` block.
 */
object RulesLoader {

    /**
     * @param cacheDir where compiled scripts are kept; a declarative file is not compiled and leaves it alone.
     * @param displayName how the file is named in locations and messages; the file name by default.
     * @throws ConfigException when the file does not exist, cannot be read as rules, or never holds `byterails { }`.
     */
    fun load(file: File, cacheDir: File? = null, displayName: String = file.name): RuleSet {
        if (!DeclarativeRules.isDeclarative(file.name)) return ScriptLoader.load(file, cacheDir, displayName)
        if (!file.isFile) throw ConfigException("the rules file ${file.absoluteFile.normalize().path} does not exist", phase = ConfigPhase.SETTINGS)
        return DeclarativeRules.load(file.readText(), displayName)
    }
}
