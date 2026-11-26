import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import javax.inject.Inject

/**
 * Android resources for every language from the translations/LANGUAGE.json files, keeping only those whose
 * English hasn't changed since they were made. See tools/translations.py and translations/README.md.
 */
abstract class GenerateTranslations : DefaultTask() {
    @get:InputDirectory abstract val translations: DirectoryProperty
    @get:InputFile abstract val english: RegularFileProperty
    @get:InputFile abstract val script: RegularFileProperty
    @get:OutputDirectory abstract val output: DirectoryProperty
    @get:Inject abstract val exec: ExecOperations

    @TaskAction
    fun run() {
        exec.exec { commandLine("python3", script.get().asFile.path, "generate", output.get().asFile.path) }
    }
}
