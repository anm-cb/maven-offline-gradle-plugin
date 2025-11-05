@file:Suppress("UnstableApiUsage")

package io.github.yubyf.mavenoffline

import io.github.yubyf.mavenoffline.consts.*
import io.github.yubyf.mavenoffline.utils.indentError
import io.github.yubyf.mavenoffline.utils.indentLifecycle
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.ConfigurationContainer
import org.gradle.api.artifacts.ResolvedArtifact
import org.gradle.api.artifacts.repositories.MavenArtifactRepository
import org.gradle.api.artifacts.repositories.PasswordCredentials
import org.gradle.api.credentials.HttpHeaderCredentials
import org.gradle.api.initialization.Settings
import org.gradle.api.internal.GradleInternal
import org.gradle.api.logging.Logger
import org.gradle.util.GradleVersion
import java.io.File
import java.util.regex.Pattern

@Suppress("unused")
abstract class MavenOfflinePlugin : Plugin<Project> {

    private lateinit var logger: Logger
    private lateinit var projectName: String

    override fun apply(project: Project) {
        projectName = project.name
        logger = project.logger

        if (project.isRoot()) {
            logger.lifecycle(
                "Apply $TAG to root project, sub projects - ${
                    project.subprojects.joinToString(",") { it.name }
                }"
            )
            logger.indentLifecycle(
                "apply $TAG for all subprojects" +
                        " since you are applying this plugin to the root project"
            )
            project.subprojects.forEach { it.plugins.apply(MavenOfflinePlugin::class.java) }
        } else {
            logger.lifecycle("Apply $TAG to project :${project.name}")
        }

        val extension = project.createMavenOfflineExtension()

        project.afterEvaluate {
            // Set up the DependencyHandlers after the project has been evaluated.
            it.setupDependencyHandlers(extension.includeClasspath)
            // Register tasks
            it.registerTask(extension)
        }
    }

    //region Extensions

    private fun ConfigurationContainer.filterDependencyHandlers(includeClasspath: Boolean): List<Configuration> =
        filter { configuration ->
            DEP_HANDLER_CONFIGURATION_NAMES.contains(configuration.name)
                    || (includeClasspath && DEP_CLASSPATH_CONFIGURATION == configuration.name)
        }

    private fun Project.setupDependencyHandlers(includeClasspath: Boolean) {
        if (isRoot()) return
        configurations.filterDependencyHandlers(includeClasspath).forEach { configuration ->
            runCatching { configuration.isCanBeResolved = true }.onFailure {
                logger.indentError("Failed to set up configuration :${configuration.name} - ${it.message}")
            }
        }
    }

    private fun Project.isRoot() = rootProject === this

    // TODO This is mostly ai-generated, but it seems to work for now
    private fun Project.resolveArtifacts(includeClasspath: Boolean): List<ResolvedArtifact> {
        // Create (or reuse) a dedicated resolvable configuration
        val fetch = configurations.findByName("mavenOfflineFetch") ?: configurations.create("mavenOfflineFetch").apply {
            isCanBeResolved = true
            isCanBeConsumed = false
        }

        // Ensure it extends from the declarable scopes that exist in this project
        val extendableNames = DEP_HANDLER_CONFIGURATION_NAMES
        extendableNames.forEach { name ->
            configurations.findByName(name)?.let { base ->
                if (fetch.hierarchy.none { it.name == base.name }) {
                    fetch.extendsFrom(base)
                }
            }
        }

        val targets = mutableListOf(fetch as Configuration)

        // Optionally include buildscript classpath (resolvable) if requested
        if (includeClasspath) {
            buildscript.configurations.findByName(DEP_CLASSPATH_CONFIGURATION)?.let { targets += it }
        }

        // Additionally, pick up already-resolvable classpaths (safe)
        targets += configurations.matching { it.isCanBeResolved && it.name.endsWith("Classpath") }

        return targets.distinct().flatMap { configuration ->
            configuration.runCatching {
                resolvedConfiguration.let { rc ->
                    if (!rc.hasError()) {
                        rc.resolvedArtifacts.asIterable()
                    } else {
                        val lenient = rc.lenientConfiguration
                        logger.indentError("Failed to resolve artifacts - ${lenient.unresolvedModuleDependencies}")
                        lenient.artifacts.asIterable()
                    }
                }
            }.onFailure {
                logger.indentError("Resolve artifacts error - ${it.message}")
            }.getOrElse { emptyList() }
        }
    }

    private fun Project.createMavenOfflineExtension() =
        extensions.create("mavenOffline", MavenOfflineExtension::class.java)

    private fun Project.registerTask(extension: MavenOfflineExtension) =
        tasks.register(PREF_TASK_NAME, MavenOfflineTask::class.java) { task ->
            logger.lifecycle("-----------")
            val artifacts = resolveArtifacts(extension.includeClasspath)
            var mavens = extension.mavens.toTypedArray()
            var artifactFilters = extension.artifactFilters.toTypedArray()
            var targetDir =
                extension.targetPath?.let {
                    File(projectDir, it).validOrNull().also { file ->
                        if (file == null) logger.error("Invalid target path - $it")
                    }
                } ?: File(projectDir, PREF_TARGET_DIR)
            var logDir = File(buildDir, PREF_LOG_DIR)
            val repos = repositories.filterIsInstance<MavenArtifactRepository>().ifEmpty {
                if (GradleVersion.version(gradle.gradleVersion) >= GradleVersion.version("7.0")) {
                    settings.dependencyResolutionManagement.repositories.filterIsInstance<MavenArtifactRepository>()
                } else {
                    emptyList()
                }
            }

            if (!isRoot()) {
                rootProject.takeIf {
                    plugins.hasPlugin(MavenOfflinePlugin::class.java) || plugins.filterIsInstance<MavenOfflinePlugin>()
                        .isNotEmpty()
                }?.extensions?.findByType(
                    MavenOfflineExtension::class.java
                )?.let { rootExtension ->
                    if (rootExtension.mavens.isNotEmpty()) {
                        logger.lifecycle(
                            "Configuration \"maven\" of $TAG in project :$projectName is overridden by mavens from root project - ${rootExtension.mavens}"
                        )
                        mavens = rootExtension.mavens.toTypedArray()
                    }
                    if (rootExtension.artifactFilters.isNotEmpty()) {
                        logger.lifecycle(
                            "Configuration \"artifactFilter\" of $TAG in project :$projectName is overridden by artifact filters from root project - ${rootExtension.artifactFilters}"
                        )
                        artifactFilters = rootExtension.artifactFilters.toTypedArray()
                    }
                    targetDir =
                        rootExtension.targetPath?.let {
                            File(rootDir, it).validOrNull().also { file ->
                                if (file == null) logger.error("Invalid target path - $it")
                            }
                        } ?: File(rootDir, PREF_TARGET_DIR)
                    logDir = File(rootProject.buildDir, PREF_LOG_DIR)
                    logger.lifecycle(
                        "Configuration \"targetDir\" of $TAG in project :$projectName is overridden by target dir from root project - ${targetDir.path}"
                    )
                } ?: logger.lifecycle("root project maven offline extension not found")
            }

            logger.lifecycle("Extracting effective repositories for project :$projectName...")
            val offlineRepos: List<Repository> = mavens.runCatching {
                flatMap {
                    repos.filter { repo ->
                        repo.url == it || runCatching {
                            Pattern.compile(it.toString()).matcher(repo.url.toString()).matches()
                        }.getOrDefault(false)
                    }.map { repo ->
                        val basic = runCatching { repo.getCredentials(PasswordCredentials::class.java) }.getOrNull()
                        val header = runCatching { repo.getCredentials(HttpHeaderCredentials::class.java) }.getOrNull()
                        val credentials = when {
                            basic != null -> Credentials.Basic(basic.username, basic.password)
                            header != null -> Credentials.Header(header.name, header.value)
                            else -> Credentials.None
                        }
                        Repository(
                            repo.name,
                            repo.url.toString().takeIf { it.endsWith("/") } ?: "${repo.url}/",
                            credentials)
                    }
                }
            }.onFailure {
                logger.indentError("Failed to extract effective repositories for project :$projectName\n\t${it.message}")
            }.getOrDefault(emptyList())

            logger.lifecycle(
                "Effective repositories of project :$projectName - ${
                    if (offlineRepos.isEmpty()) "none"
                    else offlineRepos.joinToString(", ") { it.url }
                }"
            )

            task.group = PREF_TASK_GROUP
            task.artifacts.set(
                artifacts.filter { artifact ->
                    artifactFilters.any { regex ->
                        regex.matches(artifact.id.componentIdentifier.displayName)
                    }
                }
            )
            task.offlineRepos.set(offlineRepos)
            task.targetDir.set(targetDir)
            task.cacheDir.set(File(buildDir, "intermediates/mavenoffline/cache/"))
            task.logDir.set(logDir)
        }

    //endregion
    companion object {
        private const val TAG = "maven-offline plugin"
    }
}

/**
 * Get gradle [org.gradle.api.internal.SettingsInternal] from [Project]
 * to access the [org.gradle.api.initialization.resolve.DependencyResolutionManagement.repositories] at any time.
 *
 * [Reference](https://github.com/gradle/gradle/issues/17295#issuecomment-1053620508)
 */
private val Project.settings: Settings
    get() = (gradle as GradleInternal).settings

fun File.validOrNull() = runCatching { also { canonicalPath } }.getOrNull()