import com.android.build.api.dsl.LibraryExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

/**
 * A library module: the shared Android defaults, and the namespace
 * `dev.nickolaj.pocketnix.<module's name, with - read as .>`, since a hyphen
 * is no valid package name. It names only the module's R and BuildConfig.
 */
class AndroidLibraryConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) = with(target) {
        pluginManager.apply("com.android.library")
        extensions.configure<LibraryExtension> {
            namespace = "dev.nickolaj.pocketnix." + name.replace('-', '.')
            compileOptions.useJava17()
        }
        configureAndroidDefaults()
    }
}
